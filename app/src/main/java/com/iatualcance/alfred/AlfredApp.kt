package com.iatualcance.alfred

import android.app.Application
import android.net.Uri
import com.iatualcance.alfred.ai.Assistant
import com.iatualcance.alfred.ai.Gemini
import com.iatualcance.alfred.data.Attachment
import com.iatualcance.alfred.data.Note
import com.iatualcance.alfred.data.Settings
import com.iatualcance.alfred.data.Store
import com.iatualcance.alfred.google.GoogleApi
import com.iatualcance.alfred.google.GoogleAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class QuotaExceeded : Exception("Has agotado los mensajes gratis de hoy. Con Premium no hay límite.")

class AlfredApp : Application() {
    lateinit var sv: Services
    override fun onCreate() {
        super.onCreate()
        sv = Services(this)
        com.iatualcance.alfred.notify.Notif.ensureChannel(this)
        scheduleRefresh()
        sv.start()
    }

    /** Lectura periódica del calendario para programar avisos aunque la app no se abra. */
    fun scheduleRefresh() {
        val wm = androidx.work.WorkManager.getInstance(this)
        wm.enqueueUniquePeriodicWork(
            "refresh-reminders", androidx.work.ExistingPeriodicWorkPolicy.KEEP,
            androidx.work.PeriodicWorkRequestBuilder<com.iatualcance.alfred.notify.RefreshWorker>(3, java.util.concurrent.TimeUnit.HOURS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build(),
        )
        wm.enqueueUniquePeriodicWork(
            "check-update", androidx.work.ExistingPeriodicWorkPolicy.KEEP,
            androidx.work.PeriodicWorkRequestBuilder<com.iatualcance.alfred.update.UpdateCheckWorker>(6, java.util.concurrent.TimeUnit.HOURS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build(),
        )
        wm.enqueueUniqueWork(
            "refresh-reminders-now", androidx.work.ExistingWorkPolicy.REPLACE,
            androidx.work.OneTimeWorkRequestBuilder<com.iatualcance.alfred.notify.RefreshWorker>()
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build(),
        )
    }
}

/** Todo lo que comparten las pantallas: datos, Google, Gemini y las operaciones que los combinan. */
class Services(private val app: Application) {
    val store = Store(app)
    val settings = Settings(app)
    val auth = GoogleAuth(app)
    val google = GoogleApi(auth)
    val gemini = Gemini(settings)
    val voice = com.iatualcance.alfred.voice.VoiceController(app)
    val updater = com.iatualcance.alfred.update.Updater(app, com.iatualcance.alfred.google.Http.client)
    val assistant = Assistant(gemini, google, store, settings, allows = { allows(it) }, uploadNote = { n, p -> uploadNote(n, p) }, backup = { backupToDrive() })

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    private val reminders = com.iatualcance.alfred.notify.ReminderCenter(app)
    private val remindersLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var lastFull = 0L

    /** Vigila las tareas y los ajustes de avisos para reprogramar al instante. */
    fun start() {
        scope.launch { store.tasks.collectLatest { delay(400); refreshReminders(false) } }
        scope.launch { store.notes.collectLatest { delay(400); refreshReminders(false) } }
        // Copia automática en Drive 90 s después del último cambio. Nunca se sube una copia vacía (pisaría la buena tras reinstalar).
        scope.launch {
            combine(store.notes, store.tasks, store.templates) { _, _, _ -> Unit }.drop(1).collectLatest {
                delay(90_000)
                if (hasGoogle && settings.backupAuto.value && !store.isEmpty()) runCatching { backupToDrive() }
            }
        }
        scope.launch {
            combine(listOf(settings.notifyEvents, settings.notifyTasks, settings.leadMin, settings.account, settings.dailySummary, settings.summaryMinutes)) { it.toList() }
                .drop(1).collectLatest { delay(400); refreshReminders(true) }
        }
    }

    /**
     * Recalcula y programa todos los avisos: tareas (siempre) y citas de Calendar de los próximos 14 días.
     * Si no se puede leer el calendario (sin conexión), se conservan los avisos de citas que ya había.
     */
    suspend fun refreshReminders(events: Boolean = true) = withContext(Dispatchers.Default) {
        remindersLock.withLock {
            val now = System.currentTimeMillis()
            val zone = java.time.ZoneId.systemDefault()
            val plan = mutableListOf<com.iatualcance.alfred.notify.Reminder>()
            if (settings.notifyTasks.value) store.tasks.value.mapNotNullTo(plan) { com.iatualcance.alfred.notify.Plan.taskReminder(it, now, zone) }
            store.notes.value.mapNotNullTo(plan) { com.iatualcance.alfred.notify.Plan.noteReminder(it, now) }
            val wantEvents = settings.notifyEvents.value && hasGoogle
            var fetched: List<com.iatualcance.alfred.google.CalEvent>? = null
            if (hasGoogle && (events || now - lastFull > 60_000)) {
                fetched = runCatching { val from = java.time.ZonedDateTime.now(zone); google.listEvents(from, from.plusDays(14)) }.getOrNull()
                if (fetched != null) lastFull = now
            }
            val fresh = if (wantEvents) fetched?.mapNotNull { com.iatualcance.alfred.notify.Plan.eventReminder(it, settings.leadMin.value, now) } else null
            if (settings.dailySummary.value) plan += com.iatualcance.alfred.notify.Plan.dailyReminder(settings.summaryMinutes.value, now, zone)
            when {
                !wantEvents -> {}
                fresh != null -> plan += fresh
                else -> plan += reminders.load().filter { it.id.startsWith("ev-") && it.at > now }   // sin conexión: se conservan
            }
            reminders.apply(plan.sortedBy { it.at })
            updateWidget(fetched, now, zone)
        }
        runCatching { refreshWidgetMonth() }
    }

    // ---- Premium (apagado mientras BillingConfig.ENABLED sea false: todo ilimitado)
    /** Licencia válida y vigente, o null. */
    fun licenseData(code: String = settings.license.value): com.iatualcance.alfred.billing.LicenseData? =
        (com.iatualcance.alfred.billing.Licenses.verify(code) as? com.iatualcance.alfred.billing.LicenseResult.Valid)?.data

    /** Plan de la licencia activa (null = sin licencia). */
    fun plan(): com.iatualcance.alfred.billing.Plan? = licenseData()?.let { com.iatualcance.alfred.billing.Plan.fromId(it.p) }

    /** ¿Puede usarse [f]? Con los cobros apagados, siempre. */
    fun allows(f: com.iatualcance.alfred.billing.Feature) = com.iatualcance.alfred.billing.Entitlements.allows(com.iatualcance.alfred.billing.BillingConfig.ENABLED, plan(), f)

    init { settings.effectiveBudget = { com.iatualcance.alfred.billing.Entitlements.budgetEur(com.iatualcance.alfred.billing.BillingConfig.ENABLED, plan(), settings.monthlyBudget.value) } }

    fun isPremium(code: String = settings.license.value): Boolean = !com.iatualcance.alfred.billing.BillingConfig.ENABLED || licenseData(code) != null

    /** Devuelve null si el código se ha activado, o el motivo por el que no vale. */
    fun activateLicense(code: String): String? = when (val r = com.iatualcance.alfred.billing.Licenses.verify(code)) {
        is com.iatualcance.alfred.billing.LicenseResult.Valid -> { settings.setLicense(code.filterNot { it.isWhitespace() }); null }
        is com.iatualcance.alfred.billing.LicenseResult.Invalid -> r.reason
    }

    fun aiLeftToday(): Int = (com.iatualcance.alfred.billing.BillingConfig.FREE_AI_PER_DAY - settings.aiUsedToday()).coerceAtLeast(0)

    /** Ejecuta una operación con IA descontándola de la cuota diaria si el usuario no es Premium. */
    suspend fun <T> metered(block: suspend () -> T): T {
        if (!isPremium() && aiLeftToday() <= 0) throw QuotaExceeded()
        if (settings.limitReached()) throw Exception("Has llegado al tope de IA de este mes (%.2f €). Puedes cambiarlo en Ajustes → IA.".format(settings.effectiveBudget()).replace('.', ','))
        assistant.advancedUsed = false
        val r = block()
        settings.addMessageUse(assistant.advancedUsed)
        if (com.iatualcance.alfred.billing.BillingConfig.ENABLED && !isPremium()) settings.addAiUse()
        return r
    }

    /** Notas y tareas del widget: las tareas pendientes más próximas y las últimas notas (3 líneas). */
    private fun updateWidget(@Suppress("UNUSED_PARAMETER") events: List<com.iatualcance.alfred.google.CalEvent>?, @Suppress("UNUSED_PARAMETER") now: Long, @Suppress("UNUSED_PARAMETER") zone: java.time.ZoneId) {
        val prefs = app.getSharedPreferences("widget", android.content.Context.MODE_PRIVATE)
        val tasks = store.tasks.value.filter { !it.done }.sortedWith(compareBy({ it.due ?: "9999" }, { it.createdAt })).take(3).map { "☐ " + it.title }
        val notes = store.notes.value.filter { !it.done }.sortedWith(compareByDescending<com.iatualcance.alfred.data.Note> { it.pinned }.thenByDescending { it.updatedAt })
            .take(6 - tasks.size).map { "📝 " + it.title.ifBlank { it.content.take(40).ifBlank { "Sin título" } } }
        prefs.edit().putString("notes", (tasks + notes).ifEmpty { listOf("Aún no hay notas ni tareas.") }.joinToString("\n\n")).apply()
        com.iatualcance.alfred.widget.AlfredWidget.refresh(app)
    }

    /** Lee las citas del mes que muestra el widget y guarda cuántas hay cada día. */
    suspend fun refreshWidgetMonth() = withContext(Dispatchers.IO) {
        if (!hasGoogle) return@withContext
        val prefs = app.getSharedPreferences("widget", android.content.Context.MODE_PRIVATE)
        val ym = java.time.YearMonth.now().plusMonths(prefs.getInt("monthOffset", 0).toLong())
        val zone = java.time.ZoneId.systemDefault()
        val ev = runCatching { google.listEvents(ym.atDay(1).atStartOfDay(zone), ym.plusMonths(1).atDay(1).atStartOfDay(zone)) }.getOrNull() ?: return@withContext
        val counts = ev.groupingBy { it.start.toLocalDate() }.eachCount()
        prefs.edit().putString("cal:$ym", counts.entries.joinToString(",") { "${it.key}=${it.value}" }).apply()
        com.iatualcance.alfred.widget.AlfredWidget.refresh(app)
    }

    /** Resumen de la mañana con los datos de ahora mismo. */
    suspend fun buildSummary(): Pair<String, String> = withContext(Dispatchers.Default) {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.ZonedDateTime.now(zone)
        val hm = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        val events = if (!hasGoogle) emptyList() else runCatching {
            google.listEvents(now.toLocalDate().atStartOfDay(zone), now.toLocalDate().plusDays(1).atStartOfDay(zone))
                .filter { it.allDay || it.end.isAfter(now) }.map { (if (it.allDay) "" else it.start.format(hm)) to it.title }
        }.getOrDefault(emptyList())
        val today = now.toLocalDate().toString()
        val tasks = store.tasks.value.filter { !it.done && it.due != null && it.due <= today }.map { it.title }
        val unread = if (!hasGoogle || !settings.sumMail.value) 0 else runCatching { google.listMail("in:inbox is:unread", 20).size }.getOrDefault(0)
        val mails = if (!hasGoogle || !settings.sumMail.value) emptyList() else runCatching {
            google.listMail("in:inbox is:unread is:important", 5).map { m -> m.from.substringBefore('<').trim().trim('"').ifBlank { m.from } + ": " + m.subject.take(50) }
        }.getOrDefault(emptyList())
        val dayStart = now.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = dayStart + 86_400_000L
        val notes = store.notes.value.filter { !it.done && it.remindAt != null && it.remindAt in dayStart until dayEnd }.map { it.title.ifBlank { "Sin título" } }
        val weather = if (settings.sumWeather.value) runCatching { com.iatualcance.alfred.notify.Weather.today(settings.weatherCity.value, app) }.getOrNull() else null
        val opts = com.iatualcance.alfred.notify.Plan.SummaryOpts(settings.sumEvents.value, settings.sumTasks.value, settings.sumNotes.value, settings.sumMail.value)
        com.iatualcance.alfred.notify.Plan.summary(events, tasks, unread, settings.account.value?.name?.substringBefore(' '), now.hour, notes, mails, weather, opts)
    }

    val hasAi get() = settings.apiKey.value.isNotBlank()
    val hasGoogle get() = settings.account.value != null

    suspend fun loadProfile() = settings.setAccount(google.profile())

    suspend fun disconnect() {
        settings.account.value?.let { auth.revoke(it.email) } ?: auth.invalidate()
        google.forgetCache()
        settings.setAccount(null)
    }

    private fun stamp() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Util.ES))

    private suspend fun bytes(a: Attachment) = withContext(Dispatchers.IO) { store.fileOf(a).readBytes() }

    /** Sube la nota (texto + adjuntos) a la carpeta Alfred de Drive. Las facturas y los escaneos van a su subcarpeta. */
    suspend fun uploadNote(note: Note, parentOverride: String? = null): Note {
        val sub = when {
            note.tags.any { it.equals("factura", true) } -> "Facturas"
            note.tags.any { it.equals("escaneo", true) } -> "Escaneos"
            else -> "Notas"
        }
        val parent = parentOverride ?: google.folder(sub)
        val base = Util.safeFileName(note.title.ifBlank { "Nota ${stamp()}" })
        val atts = note.attachments.map { a ->
            if (a.driveLink != null) a
            else a.copy(driveLink = google.upload(bytes(a), "$base - ${a.label}", a.mime, parent).link ?: "")
        }
        var fileId = note.driveFileId
        if (note.content.isNotBlank() || atts.isEmpty()) {
            val text = buildString {
                append(note.title).append("\n\n").append(note.content)
                if (note.tags.isNotEmpty()) append("\n\nEtiquetas: ").append(note.tags.joinToString(", "))
            }
            fileId = google.upload(text.toByteArray(), "$base.txt", "text/plain", parent, note.driveFileId).id
        }
        return store.upsertNote(note.copy(attachments = atts, driveFileId = fileId))
    }

    private suspend fun autoUpload(note: Note): Note =
        if (hasGoogle && settings.driveAuto.value) runCatching { uploadNote(note) }.getOrDefault(note) else note

    /** Documento escaneado (o PDF/imagen compartida) → nota con el fichero adjunto y, si hay IA, sus datos extraídos. */
    suspend fun documentToNote(files: List<Pair<Uri, String>>, into: Note? = null): Note = withContext(Dispatchers.IO) {
        val atts = files.map { (uri, mime) ->
            store.importUri(uri, mime, if (mime == "application/pdf") "Documento.pdf" else "Imagen.jpg")
        }
        var note = (into ?: Note(title = "Escaneo ${stamp()}", tags = listOf("escaneo")))
        note = note.copy(attachments = note.attachments + atts)
        val forAi = atts.firstOrNull { it.mime.startsWith("image/") } ?: atts.firstOrNull()
        if (hasAi && forAi != null) runCatching {
            val info = metered { assistant.analyzeDocument(bytes(forAi), forAi.mime) }
            val tags = (note.tags + if (info.isInvoice) listOf("factura") else emptyList()).distinct()
            note = note.copy(
                title = if (into == null || note.title.isBlank()) info.title else note.title,
                content = listOf(note.content, info.body).filter { it.isNotBlank() }.joinToString("\n\n"),
                tags = tags,
            )
        }
        autoUpload(store.upsertNote(note))
    }

    /** Audio grabado, elegido o compartido → nota con la transcripción y el audio adjunto. */
    suspend fun audioToNote(att: Attachment, into: Note? = null): Note {
        val text = metered { gemini.transcribe(bytes(att), att.mime) }
        val note = into ?: Note(title = "Nota de voz ${stamp()}", tags = listOf("audio"))
        val has = note.attachments.any { it.id == att.id }
        return store.upsertNote(note.copy(
            content = listOf(note.content, text).filter { it.isNotBlank() }.joinToString("\n\n"),
            attachments = if (has) note.attachments else note.attachments + att,
        ))
    }

    suspend fun backupToDrive(): String {
        val f = google.upload(store.exportAll().toByteArray(), "Copia de seguridad Alfred.json", "application/json", google.folder(null), backupId())
        return f.name
    }

    /** Recupera lo guardado en la copia de Drive (añade lo que falte). Devuelve (notas, tareas, plantillas) añadidas, o null si no hay copia. */
    suspend fun restoreFromDrive(): Triple<Int, Int, Int>? = withContext(Dispatchers.IO) {
        val id = backupId() ?: return@withContext null
        val obj = google.readJson(id)
        store.importMissing(com.iatualcance.alfred.google.Http.json.decodeFromJsonElement(com.iatualcance.alfred.data.Backup.serializer(), obj))
    }

    /** Tras una instalación limpia: si no hay datos y hay copia en Drive, la recupera sola (una vez). */
    suspend fun autoRestoreIfEmpty(): String? {
        if (settings.restoreTried || !hasGoogle || !store.isEmpty()) return null
        return try {
            val r = restoreFromDrive(); settings.restoreTried = true
            r?.let { (n, t, p) -> if (n + t + p > 0) "He recuperado de Drive: $n notas, $t tareas y $p plantillas" else null }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
    }

    private suspend fun backupId(): String? =
        google.listFiles(google.folder(null)).firstOrNull { it.name == "Copia de seguridad Alfred.json" }?.id

    /** Borra la copia de seguridad que Alfred guardó en Drive. Devuelve false si no había. */
    suspend fun deleteDriveBackup(): Boolean {
        val f = google.listFiles(google.folder(null)).firstOrNull { it.name == "Copia de seguridad Alfred.json" } ?: return false
        google.deleteFile(f.id); return true
    }

    /** Copia de todos los datos en un fichero JSON temporal, lista para compartir. */
    suspend fun exportFile(): File = withContext(Dispatchers.IO) {
        File(File(app.cacheDir, "export").apply { mkdirs() }, "alfred-datos.json").apply { writeText(store.exportAll()) }
    }

    /** "Borrar mi cuenta": retira los permisos de Google, cancela los avisos y borra todos los datos del móvil. */
    suspend fun deleteAccountAndData() {
        runCatching { disconnect() }
        reminders.apply(emptyList())
        updater.cleanup()
        wipe()
    }

    /** Descarga un adjunto de Gmail a la caché y devuelve el fichero. */
    suspend fun mailAttachmentFile(messageId: String, a: com.iatualcance.alfred.google.MailAttachment): File {
        val bytes = google.downloadAttachment(messageId, a.id)
        return withContext(Dispatchers.IO) { File(File(app.cacheDir, "mail").apply { mkdirs() }, Util.safeFileName(a.name)).apply { writeBytes(bytes) } }
    }

    /** Guarda un adjunto de Gmail como adjunto de una nota nueva. */
    suspend fun saveAttachmentToNote(messageId: String, a: com.iatualcance.alfred.google.MailAttachment, subject: String, from: String): Note {
        val bytes = google.downloadAttachment(messageId, a.id)
        val att = withContext(Dispatchers.IO) {
            val f = store.newAttachmentFile(a.name.substringAfterLast('.', "bin").take(8)); f.writeBytes(bytes)
            Attachment(fileName = f.name, mime = a.mime.ifBlank { "application/octet-stream" }, label = a.name)
        }
        return store.upsertNote(Note(title = "Adjunto: ${a.name}", content = "Del correo «$subject» de $from", tags = listOf("correo"), attachments = listOf(att)))
    }

    suspend fun saveAttachmentToDrive(messageId: String, a: com.iatualcance.alfred.google.MailAttachment) {
        google.upload(google.downloadAttachment(messageId, a.id), a.name, a.mime.ifBlank { "application/octet-stream" }, google.folder("Adjuntos"))
    }

    fun wipe() { store.deleteEverything(); settings.clear() }
}
