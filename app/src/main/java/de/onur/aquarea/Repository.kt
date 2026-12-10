package de.onur.aquarea

import android.content.Context
import android.os.Build
import de.onur.aquarea.api.ComfortCloudClient
import de.onur.aquarea.api.HeatPump
import de.onur.aquarea.api.HeatPumpStatus
import de.onur.aquarea.api.NeedsLoginException
import de.onur.aquarea.api.DailyStat
import de.onur.aquarea.api.TariffMode
import java.time.LocalDate
import java.time.YearMonth
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Verbindet API-Client, Speicher und Widget. Alle Methoden blockieren (nicht im Main-Thread aufrufen). */
class Repository private constructor(private val context: Context) {
    val storage = Storage(context)

    val client = ComfortCloudClient(
        store = storage,
        credentials = {
            val e = storage.email
            val p = storage.password
            if (e != null && p != null) e to p else null
        },
        installedAppVersion = ::installedComfortCloudVersion,
    )

    fun login(email: String, password: String): List<HeatPump> {
        client.login(email, password)
        storage.email = email
        storage.password = password
        val pumps = client.heatPumps()
        if (storage.selectedPump == null || pumps.none { it.guid == storage.selectedPump?.guid }) {
            storage.selectedPump = pumps.firstOrNull()
        }
        return pumps
    }

    fun logout() {
        client.logout()
        storage.clearAll()
        changeLog.clear()
    }

    fun pumps(): List<HeatPump> = client.heatPumps()

    private fun pump(): HeatPump =
        storage.selectedPump ?: client.heatPumps().firstOrNull()?.also { storage.selectedPump = it }
        ?: throw IllegalStateException("Keine Wärmepumpe im Konto gefunden")

    /**
     * Lädt Live-Status und den Stundenverbrauch für [days] (heute = 0, gestern = 1) und legt beides im Cache ab.
     * Gestern wird nur so lange neu geladen, bis die Werte vollständig sind (siehe [DayConsumption.isFinal]).
     * Fehler werden gespeichert, damit das Widget sie anzeigen kann.
     */
    fun refresh(days: Collection<Int> = listOf(0, 1), months: Collection<YearMonth> = emptyList()): HeatPumpStatus? {
        if (!storage.isLoggedIn) {
            storage.lastError = "Bitte in der App anmelden"
            return null
        }
        return try {
            val pump = pump()
            val status = client.status(pump)
            storage.status = status
            for (offset in days.toSortedSet()) {
                val date = LocalDate.now().minusDays(offset.toLong())
                // Heute immer laden. Vergangene Tage so lange neu laden, bis sie nach Tagesende
                // geholt wurden: Ein tagsüber (z. B. um 16 Uhr) gespeicherter Tag hätte sonst für
                // immer nur die Stunden bis zum Abrufzeitpunkt (Comfort Cloud zeigt alle 24).
                if (offset == 0 || storage.consumption(date.toString())?.isFinal() != true) {
                    runCatching { client.dayConsumption(pump, date) }.getOrNull()?.let(storage::saveConsumption)
                }
            }
            refreshPeriods(pump, months)
            storage.lastRefresh = System.currentTimeMillis()
            storage.lastError = null
            status
        } catch (e: NeedsLoginException) {
            storage.lastError = "Anmeldung abgelaufen – bitte App öffnen"
            null
        } catch (e: Exception) {
            // Vom System abgebrochen (z.B. Akku-Sparen): kein echter Fehler, beim nächsten Mal klappt es
            val interrupted = e is InterruptedException || e is java.io.InterruptedIOException ||
                e.cause is InterruptedException || Thread.currentThread().isInterrupted
            if (!interrupted) storage.lastError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    /**
     * Monatsdaten (Tageswerte) für Kosten, Wochen- und Monatsansicht. Der laufende Monat wird bei jedem
     * Abruf neu geladen, vergangene nur, bis sie vollständig sind. Die Jahreswerte (für die automatische
     * Preisstufe) höchstens alle 6 Stunden. Fehler hier stören den restlichen Abruf nicht.
     */
    private fun refreshPeriods(pump: HeatPump, extra: Collection<YearMonth>) {
        val now = YearMonth.now()
        for (m in (extra + now).toSortedSet()) {
            if (m.isAfter(now)) continue
            val cached = storage.period(m.toString())
            if (m == now || cached?.isFinal() != true) {
                runCatching { client.monthConsumption(pump, m) }.getOrNull()?.let(storage::savePeriod)
            }
        }
        val year = storage.period(LocalDate.now().year.toString())
        if (storage.tariff.mode == TariffMode.AUTO && (year == null || System.currentTimeMillis() - year.fetchedAt > 6 * 3600_000L)) {
            runCatching { client.yearConsumption(pump, LocalDate.now().year) }.getOrNull()?.let(storage::savePeriod)
        }
        updateHistory()
    }

    /** Abgeschlossene Tage in die Auswertung Außentemperatur/Verbrauch übernehmen. */
    fun updateHistory() {
        val today = LocalDate.now()
        val stats = mutableListOf<DailyStat>()
        // aus den Monatsdaten der letzten 3 Monate
        for (back in 0L..2L) {
            val m = YearMonth.from(today).minusMonths(back)
            storage.period(m.toString())?.items?.forEach { item ->
                val date = m.atDay(item.index.coerceAtMost(m.lengthOfMonth()))
                if (date.isBefore(today) && item.total > 0) {
                    stats += DailyStat(date.toString(), item.heat, item.cool, item.hotWater, item.outdoorTemp)
                }
            }
        }
        // aus vollständigen Stundenwerten (liefern die Außentemperatur, falls die Monatswerte sie nicht haben)
        for (back in 1L..13L) {
            val date = today.minusDays(back)
            val day = storage.consumption(date.toString())?.takeIf { it.isFinal() } ?: continue
            val temps = day.hours.mapNotNull { it.outdoorTemp }
            if (day.total > 0) stats += DailyStat(
                date.toString(), day.hours.sumOf { it.heat }, day.hours.sumOf { it.cool }, day.hours.sumOf { it.hotWater },
                temps.takeIf { it.size >= 12 }?.average(),
            )
        }
        // pro Tag: Eintrag mit Temperatur bevorzugen
        storage.putDailyStats(stats.groupBy { it.date }.map { (_, l) -> l.firstOrNull { it.outdoorTemp != null } ?: l.first() })
    }

    /**
     * Für die Auswertung fehlende Tage (bis [daysBack] zurück) einzeln mit Stundenwerten laden, damit
     * jeder Tag eine mittlere Außentemperatur hat. Langsam (ein Abruf pro Tag), daher nur auf Knopfdruck.
     */
    fun backfillHistory(daysBack: Int = 30, onProgress: (Int, Int) -> Unit = { _, _ -> }) {
        val pump = pump()
        val have = storage.dailyStats().filter { it.outdoorTemp != null }.map { it.date }.toSet()
        val missing = (1..daysBack).map { LocalDate.now().minusDays(it.toLong()) }.filter { it.toString() !in have }
        val stats = mutableListOf<DailyStat>()
        missing.forEachIndexed { i, date ->
            onProgress(i + 1, missing.size)
            val day = runCatching { client.dayConsumption(pump, date) }.getOrNull() ?: return@forEachIndexed
            val temps = day.hours.mapNotNull { it.outdoorTemp }
            if (day.total > 0) stats += DailyStat(
                date.toString(), day.hours.sumOf { it.heat }, day.hours.sumOf { it.cool }, day.hours.sumOf { it.hotWater },
                temps.takeIf { it.isNotEmpty() }?.average(),
            )
        }
        storage.putDailyStats(stats)
    }

    /** Führt einen Steuerbefehl aus und lädt danach den Status neu. */
    fun control(action: (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit): HeatPumpStatus? {
        val pump = pump()
        val current = storage.status ?: client.status(pump)
        action(client, pump, current)
        // Die Wärmepumpe übernimmt Befehle mit etwas Verzögerung
        Thread.sleep(2500)
        return refresh()
    }

    val changeLog = ChangeLog(context)

    /**
     * Änderung nachvollziehbar senden: Eintrag im [ChangeLog] anlegen, Befehl senden, danach den
     * Status der Pumpe mehrmals neu lesen, bis [read] den Zielwert [target] meldet (bestätigt)
     * oder die Wartezeit um ist (nicht bestätigt). Jeder Zwischenschritt geht an [onStep].
     * Blockiert bis zu ca. 20 s – nicht im Main-Thread aufrufen.
     */
    fun tracked(
        source: String,
        what: String,
        target: String,
        read: (HeatPumpStatus) -> String?,
        action: (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit,
        onStep: (ChangeLog.Entry) -> Unit = {},
    ): ChangeLog.Entry {
        val now = System.currentTimeMillis()
        val current = storage.status
        var entry = ChangeLog.Entry(now, now, source, what, current?.let(read), target, ChangeLog.Result.SENDING)
        fun step(e: ChangeLog.Entry): ChangeLog.Entry { changeLog.put(e); onStep(e); return e }
        step(entry)
        try {
            val pump = pump()
            action(client, pump, current ?: client.status(pump))
            entry = step(entry.copy(result = ChangeLog.Result.SENT))
            var actual: String? = null
            // Die Pumpe übernimmt Befehle mit Verzögerung: nach 3, 8 und 18 s nachsehen
            for (wait in longArrayOf(3000, 5000, 10000)) {
                Thread.sleep(wait)
                val s = runCatching { client.status(pump) }.getOrNull() ?: continue
                storage.status = s
                storage.lastRefresh = System.currentTimeMillis()
                actual = read(s)
                if (actual == target) {
                    return step(entry.copy(result = ChangeLog.Result.CONFIRMED, detail = actual, checkedAt = System.currentTimeMillis()))
                }
            }
            return step(entry.copy(
                result = ChangeLog.Result.NOT_CONFIRMED,
                detail = actual ?: "keine Antwort",
                checkedAt = System.currentTimeMillis(),
            ))
        } catch (e: Exception) {
            val msg = if (e is NeedsLoginException) "Anmeldung abgelaufen" else e.message ?: e.javaClass.simpleName
            return step(entry.copy(result = ChangeLog.Result.ERROR, detail = msg, checkedAt = System.currentTimeMillis()))
        }
    }

    private class Pending(val target: String, val gen: Long)

    private val pending = ConcurrentHashMap<String, Pending>()
    private val generation = AtomicLong()
    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(4)

    /** Wert, der für diese Einstellung gerade noch auf das Senden wartet (oder gesendet wird), sonst null. */
    fun pendingTarget(key: String): String? = pending[key]?.target

    /**
     * Änderung entprellt senden: Erst wenn [DEBOUNCE_MS] lang keine weitere Eingabe für dieselbe
     * Einstellung ([key]) kam, wird der zuletzt eingegebene Wert gesendet. So kann man z. B. Leise-Stufe
     * 1 → 2 → 3 oder Warmwasser 55 → 50 schnell durchtippen. Bis dahin zeigt [pendingTarget] den neuen Wert.
     * Ist der Zielwert am Ende schon eingestellt, wird nichts gesendet. [onStep] bekommt die Zwischenschritte
     * des Änderungsprotokolls, [onDone] das Endergebnis (null = nichts zu senden). Beide laufen in einem
     * Hintergrund-Thread.
     */
    fun queue(
        key: String,
        source: String,
        what: String,
        target: String,
        read: (HeatPumpStatus) -> String?,
        action: (ComfortCloudClient, HeatPump, HeatPumpStatus) -> Unit,
        onStep: (ChangeLog.Entry) -> Unit = {},
        onDone: (ChangeLog.Entry?) -> Unit = {},
    ) {
        val mine = Pending(target, generation.incrementAndGet())
        pending[key] = mine
        scheduler.schedule({
            if (pending[key] !== mine) return@schedule // inzwischen kam eine neuere Eingabe
            val entry = try {
                val now = storage.status
                if (now != null && read(now) == target) null // ist schon so eingestellt
                else tracked(source, what, target, read, action, onStep)
            } catch (_: Exception) {
                null
            } finally {
                pending.remove(key, mine)
            }
            onDone(entry)
        }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
    }

    private fun installedComfortCloudVersion(): String? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(ComfortCloudClient.COMFORT_CLOUD_PACKAGE, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ComfortCloudClient.COMFORT_CLOUD_PACKAGE, 0)
        }
        info.versionName
    }.getOrNull()

    companion object {
        /** So lange muss Ruhe sein, bevor eine Änderung an die Pumpe geht. */
        const val DEBOUNCE_MS = 2000L

        @Volatile
        private var instance: Repository? = null

        fun get(context: Context): Repository =
            instance ?: synchronized(this) {
                instance ?: Repository(context.applicationContext).also { instance = it }
            }
    }
}
