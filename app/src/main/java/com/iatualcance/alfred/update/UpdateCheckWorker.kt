package com.iatualcance.alfred.update

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.iatualcance.alfred.AlfredApp
import com.iatualcance.alfred.notify.Notif
import com.iatualcance.alfred.notify.Reminder

/**
 * Cada pocas horas mira si hay una versión nueva y, si la hay, avisa con una notificación. Al tocarla, Alfred se abre,
 * descarga la versión y lanza el instalador de Android. Solo avisa una vez por versión.
 */
class UpdateCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as AlfredApp
        if (!app.sv.settings.autoUpdate.value) return Result.success()
        val info = app.sv.updater.check(install = false, quiet = true) ?: return Result.success()
        val prefs = applicationContext.getSharedPreferences("updates", Context.MODE_PRIVATE)
        if (prefs.getInt("notified", 0) < info.versionCode) {
            Notif.show(
                applicationContext,
                Reminder("update-${info.versionCode}", System.currentTimeMillis(), "Hay una versión nueva de Alfred", "Alfred ${info.versionName} está lista. Toca para descargarla e instalarla.", "actualizar"),
            )
            prefs.edit().putInt("notified", info.versionCode).apply()
        }
        return Result.success()
    }
}
