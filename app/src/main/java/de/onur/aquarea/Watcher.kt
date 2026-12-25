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
    private const val CHANNEL_FAULT = "lwp_alerts"
    private const val CHANNEL_INFO = "lwp_info"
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
            if (storage.notifiedFault != null) {
                // Störung ist behoben: alte Meldung samt Zahl am App-Symbol entfernen
                runCatching { context.getSystemService(NotificationManager::class.java).cancel(ID_FAULT) }
            }
            storage.notifiedFault = null
        } else {
            val key = faults.joinToString(", ")
            if (storage.notifyFaults && key != storage.notifiedFault) {
                notify(context, ID_FAULT, "⚠ Störung an der Wärmepumpe", "Fehler $key. Details stehen in der Comfort-Cloud-App.", fault = true)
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
                context, ID_LIMIT, "Hoher Stromverbrauch heute",
                String.format(Locale.GERMANY, "Wärmepumpe: %.1f kWh (≈ %s). Dein Grenzwert sind %.0f kWh, änderbar in der App unter „Benachrichtigungen“.", kwh, euro, storage.limitKwh),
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

    /**
     * Zwei Kanäle: Nur eine Störung darf eine Zahl am App-Symbol auslösen, alles andere ist reiner Status.
     * Der Status-Kanal hat eine eigene ID, weil Android den Badge eines bestehenden Kanals nicht mehr ändern lässt.
     */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        // Für einen bestehenden Kanal übernimmt Android hier nur Name und Beschreibung
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_FAULT, "Wärmepumpe: Störung", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Meldung, wenn die Wärmepumpe eine Störung hat"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_INFO, "Wärmepumpe: Verbrauch und Automatik", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Hoher Tagesverbrauch, Urlaubsplan und PV-Überschuss, ohne Zahl am App-Symbol"
                setShowBadge(false)
            }
        )
    }

    /** Die App wird angesehen: Meldungen aus der Leiste nehmen, nachlesen geht in der App ([AlertLog]). */
    fun clearNotifications(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancelAll() }
    }

    fun notify(context: Context, id: Int, title: String, text: String, fault: Boolean = false) {
        AlertLog(context).add(title, text)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        ensureChannel(context)
        val target = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(context, id, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(context, if (fault) CHANNEL_FAULT else CHANNEL_INFO)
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
