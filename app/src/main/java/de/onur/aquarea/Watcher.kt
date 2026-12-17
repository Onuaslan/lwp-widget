package de.onur.aquarea

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.time.LocalDate
import java.util.Locale

/**
 * Läuft nach jedem Abruf (auch im Hintergrund alle 15 Minuten):
 * - meldet eine neue Störung der Wärmepumpe,
 * - meldet, wenn der Tagesverbrauch den eingestellten Grenzwert überschreitet (einmal pro Tag),
 * - führt den Urlaubsplan aus (Urlaubsmodus am ersten Tag an, am Rückkehrtag aus).
 * Android kann Hintergrund-Abrufe bei selten genutzten Apps verzögern, daher kann eine Meldung auch
 * etwas später kommen.
 */
object Watcher {
    private const val CHANNEL = "lwp_alerts"
    private const val ID_FAULT = 2001
    private const val ID_LIMIT = 2002
    private const val ID_HOLIDAY = 2003

    fun check(context: Context) {
        val repo = Repository.get(context)
        val storage = repo.storage
        val status = storage.status ?: return

        // Störung
        val faults = status.faults
        if (faults.isEmpty()) {
            storage.notifiedFault = null
        } else {
            val key = faults.joinToString(", ")
            if (storage.notifyFaults && key != storage.notifiedFault) {
                notify(context, ID_FAULT, "⚠ Wärmepumpe meldet eine Störung", "Fehler $key. Details in der Comfort-Cloud-App.", comfortCloud = true)
            }
            storage.notifiedFault = key
        }

        // Tagesverbrauch über Grenzwert
        val today = LocalDate.now()
        val kwh = storage.consumption(today.toString())?.total ?: 0.0
        if (storage.notifyLimit && kwh > storage.limitKwh && storage.notifiedLimitDate != today.toString()) {
            storage.notifiedLimitDate = today.toString()
            val euro = Periods.euro(Periods.cost(storage, kwh, today, 1))
            notify(
                context, ID_LIMIT, "Hoher Verbrauch heute",
                String.format(Locale.GERMANY, "%.1f kWh, über deinem Grenzwert von %.0f kWh (≈ %s).", kwh, storage.limitKwh, euro),
            )
        }

        runHolidayPlan(context, repo)

        // PV-Überschuss → Warmwasser: z. B. bei 55 °C zurückschalten, auch wenn gerade keine PV-Werte kommen
        runCatching { PvSurplus.evaluate(context) }
    }

    private fun runHolidayPlan(context: Context, repo: Repository) {
        val storage = repo.storage
        val status = storage.status ?: return
        val from = storage.holidayFrom?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return
        val back = storage.holidayBack?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return
        val today = LocalDate.now()
        val pump = storage.selectedPump ?: return
        val now = System.currentTimeMillis()
        when {
            !today.isBefore(back) -> {
                // Rückkehrtag: Urlaubsmodus aus (nur wenn die App ihn eingeschaltet hat) und Plan löschen
                if (storage.holidayStarted && status.holidayTimer) {
                    try {
                        repo.client.setHolidayTimer(pump, false)
                        repo.changeLog.put(ChangeLog.Entry(now, now, "Urlaubsplan", "Urlaubsmodus", "ein", "aus", ChangeLog.Result.SENT))
                    } catch (e: Exception) {
                        return // beim nächsten Abruf nochmal versuchen
                    }
                }
                storage.holidayFrom = null
                storage.holidayBack = null
                storage.holidayStarted = false
                storage.holidayNote = null
                notify(context, ID_HOLIDAY, "Willkommen zurück", "Der Urlaubsmodus ist wieder aus, die Wärmepumpe heizt normal.")
            }
            !today.isBefore(from) && !storage.holidayStarted -> {
                if (!status.holidayTimer) {
                    try {
                        repo.client.setHolidayTimer(pump, true)
                        repo.changeLog.put(ChangeLog.Entry(now, now, "Urlaubsplan", "Urlaubsmodus", "aus", "ein", ChangeLog.Result.SENT))
                    } catch (e: Exception) {
                        return
                    }
                }
                storage.holidayStarted = true
                notify(context, ID_HOLIDAY, "Urlaubsmodus ist an", "Bis zur Rückkehr am ${back.dayOfMonth}.${back.monthValue}.${back.year}. Dann schaltet die App ihn wieder aus.")
            }
        }
    }

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Wärmepumpe: Störung und Verbrauch", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Meldungen bei Störung, hohem Tagesverbrauch und zum Urlaubsplan"
                }
            )
        }
    }

    fun notify(context: Context, id: Int, title: String, text: String, comfortCloud: Boolean = false) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        ensureChannel(context)
        val target = (if (comfortCloud) context.packageManager.getLaunchIntentForPackage(de.onur.aquarea.api.ComfortCloudClient.COMFORT_CLOUD_PACKAGE) else null)
            ?: Intent(context, MainActivity::class.java)
        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(context, id, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_ui_flame)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(id, n) }
    }
}
