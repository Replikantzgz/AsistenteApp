package com.iatualcance.alfred.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Account(val name: String, val email: String, val photo: String?)

const val DEFAULT_MODEL = "gemini-flash-lite-latest"

/** Ajustes de la app. La clave de Gemini se guarda cifrada con el almacén de claves de Android. */
class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("alfred", Context.MODE_PRIVATE)

    val account = MutableStateFlow(
        p.getString("email", null)?.let { Account(p.getString("name", "") ?: "", it, p.getString("photo", null)) }
    )
    val apiKey = MutableStateFlow(p.getString("gemini", null)?.let { Crypto.decrypt(it) } ?: "")
    val model = MutableStateFlow(p.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL)
    val driveAuto = MutableStateFlow(p.getBoolean("driveAuto", true))
    val notifyEvents = MutableStateFlow(p.getBoolean("notifyEvents", true))
    val notifyTasks = MutableStateFlow(p.getBoolean("notifyTasks", true))
    val leadMin = MutableStateFlow(p.getInt("leadMin", 15))
    val dailySummary = MutableStateFlow(p.getBoolean("dailySummary", true))
    val summaryMinutes = MutableStateFlow(p.getInt("summaryMinutes", 8 * 60))
    /** Copia automática de notas, tareas y plantillas en Drive. */
    val backupAuto = MutableStateFlow(p.getBoolean("backupAuto", true))
    fun setBackupAuto(v: Boolean) { backupAuto.value = v; p.edit().putBoolean("backupAuto", v).apply() }
    /** Ya se intentó recuperar la copia de Drive en esta instalación. */
    var restoreTried: Boolean get() = p.getBoolean("restoreTried", false); set(v) { p.edit().putBoolean("restoreTried", v).apply() }
    val skin = MutableStateFlow(p.getString("skin", "pokemon") ?: "pokemon").also { com.iatualcance.alfred.ui.Skins.current = com.iatualcance.alfred.ui.Skins.byId(it.value) }
    // ---- Consumo de IA del mes (en el propio móvil). Los precios son una estimación y hay que contrastarlos con la página de Gemini.
    private fun month() = java.time.YearMonth.now().toString()
    data class Usage(val msgs: Int = 0, val advanced: Int = 0, val liteIn: Long = 0, val liteOut: Long = 0, val proIn: Long = 0, val proOut: Long = 0) {
        val tokens get() = liteIn + liteOut + proIn + proOut
        /** Coste estimado en euros: Flash-Lite a 0,25/1,50 $ y Flash a 0,30/2,50 $ por millón (cifras prudentes), a 0,93 €/$. */
        val costEur get() = (liteIn * 0.25 + liteOut * 1.5 + proIn * 0.30 + proOut * 2.5) / 1e6 * 0.93
    }
    private fun readUsage(): Usage { val m = month(); return Usage(p.getInt("u:$m:msgs", 0), p.getInt("u:$m:adv", 0), p.getLong("u:$m:li", 0), p.getLong("u:$m:lo", 0), p.getLong("u:$m:pi", 0), p.getLong("u:$m:po", 0)) }
    val usage = MutableStateFlow(readUsage())
    /** Tope mensual de coste de IA en euros que fija el propietario (0 = sin tope). Con los cobros activados manda el del plan. */
    val monthlyBudget = MutableStateFlow(p.getFloat("monthlyBudgetEur", 6f).toDouble())
    fun setMonthlyBudget(v: Double) { monthlyBudget.value = v.coerceAtLeast(0.0); p.edit().putFloat("monthlyBudgetEur", monthlyBudget.value.toFloat()).apply() }
    /** Aviso pendiente de mostrar al usuario (por ejemplo, "vas por el 80 %"). */
    val notice = MutableStateFlow<String?>(null)
    /** Plan efectivo y su tope; los pone Services según la licencia. */
    @Volatile var effectiveBudget: () -> Double = { monthlyBudget.value }
    @Synchronized fun addMessageUse(advanced: Boolean) {
        val m = month(); val u = readUsage()
        p.edit().putInt("u:$m:msgs", u.msgs + 1).apply { if (advanced) putInt("u:$m:adv", u.advanced + 1) }.apply()
        usage.value = readUsage()
    }
    @Synchronized fun addTokens(model: String, input: Long, output: Long) {
        val m = month(); val lite = "lite" in model
        val before = readUsage().costEur
        val e = p.edit()
        if (lite) { e.putLong("u:$m:li", p.getLong("u:$m:li", 0) + input); e.putLong("u:$m:lo", p.getLong("u:$m:lo", 0) + output) }
        else { e.putLong("u:$m:pi", p.getLong("u:$m:pi", 0) + input); e.putLong("u:$m:po", p.getLong("u:$m:po", 0) + output) }
        e.apply(); usage.value = readUsage()
        val budget = effectiveBudget()
        when (com.iatualcance.alfred.billing.Entitlements.threshold(before, usage.value.costEur, budget)) {
            80 -> notice.value = "Llevas el 80 % del tope de IA de este mes (%.2f de %.2f €).".format(usage.value.costEur, budget).replace('.', ',')
            100 -> notice.value = "Has llegado al tope de IA de este mes (%.2f €). Cambia el tope en Ajustes → IA o espera al mes que viene.".format(budget).replace('.', ',')
        }
    }
    fun limitReached(): Boolean { val b = effectiveBudget(); return b > 0 && readUsage().costEur >= b }

    fun setSkin(id: String) { skin.value = id; p.edit().putString("skin", id).apply(); com.iatualcance.alfred.ui.Skins.current = com.iatualcance.alfred.ui.Skins.byId(id) }
    val sumEvents = MutableStateFlow(p.getBoolean("sumEvents", true))
    val sumTasks = MutableStateFlow(p.getBoolean("sumTasks", true))
    val sumNotes = MutableStateFlow(p.getBoolean("sumNotes", true))
    val sumMail = MutableStateFlow(p.getBoolean("sumMail", true))
    val sumWeather = MutableStateFlow(p.getBoolean("sumWeather", true))
    val weatherCity = MutableStateFlow(p.getString("weatherCity", "") ?: "")
    fun setSumEvents(v: Boolean) { sumEvents.value = v; p.edit().putBoolean("sumEvents", v).apply() }
    fun setSumTasks(v: Boolean) { sumTasks.value = v; p.edit().putBoolean("sumTasks", v).apply() }
    fun setSumNotes(v: Boolean) { sumNotes.value = v; p.edit().putBoolean("sumNotes", v).apply() }
    fun setSumMail(v: Boolean) { sumMail.value = v; p.edit().putBoolean("sumMail", v).apply() }
    fun setSumWeather(v: Boolean) { sumWeather.value = v; p.edit().putBoolean("sumWeather", v).apply() }
    fun setWeatherCity(v: String) { weatherCity.value = v.trim(); p.edit().putString("weatherCity", v.trim()).apply() }
    val speakReplies = MutableStateFlow(p.getBoolean("speakReplies", false))
    val autoUpdate = MutableStateFlow(p.getBoolean("autoUpdate", true))
    val license = MutableStateFlow(p.getString("license", "") ?: "")
    private val aiDay get() = p.getString("aiDay", "") ?: ""
    /** Mensajes de IA usados hoy. */
    val aiToday = MutableStateFlow(if (aiDay == java.time.LocalDate.now().toString()) p.getInt("aiCount", 0) else 0)

    fun setAccount(a: Account?) {
        account.value = a
        p.edit().apply {
            if (a == null) { remove("email"); remove("name"); remove("photo") }
            else { putString("email", a.email); putString("name", a.name); putString("photo", a.photo) }
        }.apply()
    }

    fun setModel(m: String) { model.value = m; p.edit().putString("model", m).apply() }
    fun setApiKey(k: String) {
        apiKey.value = k.trim()
        p.edit().apply { if (k.isBlank()) remove("gemini") else putString("gemini", Crypto.encrypt(k.trim())) }.apply()
    }

    fun setDriveAuto(v: Boolean) { driveAuto.value = v; p.edit().putBoolean("driveAuto", v).apply() }
    fun setNotifyEvents(v: Boolean) { notifyEvents.value = v; p.edit().putBoolean("notifyEvents", v).apply() }
    fun setNotifyTasks(v: Boolean) { notifyTasks.value = v; p.edit().putBoolean("notifyTasks", v).apply() }
    fun setLeadMin(v: Int) { leadMin.value = v; p.edit().putInt("leadMin", v).apply() }
    fun setDailySummary(v: Boolean) { dailySummary.value = v; p.edit().putBoolean("dailySummary", v).apply() }
    fun setSummaryMinutes(v: Int) { summaryMinutes.value = v; p.edit().putInt("summaryMinutes", v).apply() }
    fun setSpeakReplies(v: Boolean) { speakReplies.value = v; p.edit().putBoolean("speakReplies", v).apply() }
    fun setAutoUpdate(v: Boolean) { autoUpdate.value = v; p.edit().putBoolean("autoUpdate", v).apply() }
    fun setLicense(code: String) { license.value = code; p.edit().putString("license", code).apply() }
    fun addAiUse() {
        val today = java.time.LocalDate.now().toString()
        val n = (if (aiDay == today) p.getInt("aiCount", 0) else 0) + 1
        p.edit().putString("aiDay", today).putInt("aiCount", n).apply(); aiToday.value = n
    }
    fun aiUsedToday(): Int = if (aiDay == java.time.LocalDate.now().toString()) p.getInt("aiCount", 0) else 0
    /** Vuelve a los valores de fábrica de los ajustes, sin tocar la clave de Gemini, la licencia ni la cuenta. */
    fun resetPreferences() {
        p.edit().remove("notifyEvents").remove("notifyTasks").remove("leadMin").remove("driveAuto").remove("autoUpdate").remove("speakReplies").remove("dailySummary").remove("summaryMinutes").remove("model").apply()
        notifyEvents.value = true; notifyTasks.value = true; leadMin.value = 15; driveAuto.value = true; autoUpdate.value = true; speakReplies.value = false; dailySummary.value = true; summaryMinutes.value = 8 * 60; model.value = DEFAULT_MODEL
    }
    fun clear() { val keep = license.value; p.edit().clear().putString("license", keep).apply(); account.value = null; apiKey.value = ""; model.value = DEFAULT_MODEL }
}

private object Crypto {
    private const val ALIAS = "alfred_clave"
    private const val T = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return kg.generateKey()
    }

    fun encrypt(s: String): String {
        val c = Cipher.getInstance(T)
        c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }

    fun decrypt(s: String): String? = runCatching {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance(T)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        String(c.doFinal(b, 12, b.size - 12))
    }.getOrNull()
}
