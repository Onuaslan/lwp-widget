package de.onur.aquarea.api

import kotlinx.serialization.Serializable

/**
 * PV-Überschuss → Warmwasser: reine Entscheidungslogik (ohne Android), damit sie testbar ist.
 *
 * Ablauf:
 * - Überschuss ≥ [Settings.startSurplusW] und Batterie ≥ [Settings.minSocPct], beides mindestens
 *   [Settings.surplusMinutes] durchgehend, und Speicher ≤ Ziel − Hysterese → Warmwasser einschalten.
 *   Vorher wird die Betriebsart gemerkt (z. B. Heizen), eingeschaltet wird die passende Stufe mit
 *   Warmwasser (Heizen → Heizen + WW, Kühlen → Kühlen + WW).
 * - Ein laufender Vorgang wird NICHT mehr von PV-Werten beendet: häufiges Aus- und Einschalten schadet
 *   der Wärmepumpe. Schluss ist erst, wenn das Ziel erreicht ist, die Pumpe selbst fertig meldet oder
 *   (nur als Notbremse) nach [Settings.safetyLimitMinutes].
 * - Danach stellt die Pumpe nach „Warmwasser erzwingen“ laut Panasonic selbst auf den gemerkten Stand
 *   zurück. Die App prüft das einige Minuten später und korrigiert nur, wenn es nicht stimmt.
 * - Hat jemand die Betriebsart während des Laufs von Hand geändert, wird nichts zurückgestellt.
 */
object PvSurplusRule {

    @Serializable
    data class Settings(
        val enabled: Boolean = false,
        /** Ab so viel Überschuss (Einspeisung plus Batterieladung) wird eingeschaltet. */
        val startSurplusW: Int = 1500,
        /** Die Batterie muss mindestens so voll sein (%). */
        val minSocPct: Int = 20,
        /** So lange müssen Überschuss und Ladestand durchgehend passen. */
        val surplusMinutes: Int = 15,
        /** Warmwasser-Ziel: bei dieser Speichertemperatur ist Schluss. */
        val targetTemp: Int = 55,
        /** Eingeschaltet wird nur, wenn der Speicher mindestens so viel kälter als das Ziel ist. */
        val hysteresisK: Int = 5,
        /** Notbremse, falls das Ziel nie erreicht wird. */
        val safetyLimitMinutes: Int = 360,
        /** Pause nach einem Lauf, bevor wieder eingeschaltet werden darf. */
        val cooldownMinutes: Int = 30,
        /** „Warmwasser erzwingen“ dazuschalten, damit die Pumpe sofort startet. */
        val forceHotWater: Boolean = true,
    )

    /** Werte aus der PV-App. Netz: + Bezug, − Einspeisung. Batterie: + laden, − entladen. */
    @Serializable
    data class PvReading(
        val gridW: Double?,
        val batteryW: Double? = null,
        val batterySocPct: Double? = null,
        val pvW: Double? = null,
        /** Zeitpunkt der Messung (Unix-ms). */
        val time: Long,
        /** Zeitpunkt des Ladestands, falls er aus einem früheren Messwert übernommen wurde. */
        val socTime: Long? = null,
    )

    /** Was die Automatik gerade geschaltet hat (null = nichts aktiv). */
    @Serializable
    data class Run(
        val startedAt: Long,
        val previous: Operation,
        val applied: Operation,
        /** Warmwasser-Soll vor dem Start, falls die Automatik es geändert hat. */
        val previousTankSet: Int? = null,
        val forced: Boolean = false,
        /** Zieltemperatur dieses Laufs; spätere Änderungen in den Einstellungen gelten erst für den nächsten. */
        val target: Int? = null,
        /** Die Pumpe hat „Warmwasser erzwingen“ nach dem Start gemeldet. */
        val forceSeen: Boolean = false,
        /** Warmwasser beendet, es wird nur noch geprüft, ob die alte Betriebsart wieder läuft. */
        val finishedAt: Long? = null,
        val restoreTries: Int = 0,
    )

    sealed class Decision {
        object Nothing : Decision()
        data class Start(val previous: Operation, val applied: Operation, val target: Int, val reason: String) : Decision()
        data class Stop(val reason: String) : Decision()
        /** Betriebsart wurde von Hand geändert: Automatik beendet, nichts zurückstellen. */
        data class Abandon(val reason: String) : Decision()
        /** Nach dem Lauf steht die Pumpe noch auf Warmwasser: gemerkte Betriebsart senden. */
        object Restore : Decision()
        /** Nach dem Lauf ist alles, wie es sein soll. */
        object Done : Decision()
    }

    /** PV-Werte gelten so lange als aktuell (PV-App ruft alle 15 Minuten ab, plus Puffer). */
    const val MAX_PV_AGE_MS = 40 * 60_000L

    /** So lange nach dem Umschalten zählt eine abweichende Betriebsart noch nicht. */
    const val SETTLE_MS = 5 * 60_000L

    /** Die Abrufe kommen nicht auf die Sekunde genau: 14 von 15 Minuten reichen. */
    const val TIMER_TOLERANCE_MS = 60_000L

    const val MAX_RESTORE_TRIES = 2

    /** Überschuss = PV minus Hausverbrauch = Einspeisung plus Batterieladung (Entladung zieht ab). */
    fun surplus(pv: PvReading): Double = -(pv.gridW ?: 0.0) + (pv.batteryW ?: 0.0)

    /**
     * Fehlt der Ladestand in [pv], gilt der letzte echte Wert weiter, solange er höchstens [MAX_PV_AGE_MS]
     * alt ist. Er ändert sich langsam, und ein einzelner Aussetzer soll die 15 Minuten nicht neu starten.
     */
    fun fillBatteryLevel(last: PvReading?, pv: PvReading): PvReading {
        if (pv.batterySocPct != null || last?.batterySocPct == null) return pv
        val measured = last.socTime ?: last.time
        return if (pv.time - measured in 0..MAX_PV_AGE_MS) pv.copy(batterySocPct = last.batterySocPct, socTime = measured) else pv
    }

    /** Überschuss und Ladestand passen in diesem Moment. Ohne bekannten Ladestand nie. */
    fun conditionMet(s: Settings, pv: PvReading): Boolean =
        pv.gridW != null && surplus(pv) >= s.startSurplusW && (pv.batterySocPct ?: -1.0) >= s.minSocPct

    /**
     * Seit wann die Bedingung durchgehend erfüllt ist, fortgeschrieben mit dem neuen Messwert [pv]
     * (null = gerade nicht erfüllt). Nach einer Datenlücke beginnt die Zeit neu.
     */
    fun surplusSince(s: Settings, last: PvReading?, lastSince: Long?, pv: PvReading): Long? = when {
        !conditionMet(s, pv) -> null
        last == null || lastSince == null -> pv.time
        pv.time - last.time !in 0..MAX_PV_AGE_MS -> pv.time
        else -> lastSince
    }

    /** Merkt sich, dass die Pumpe „Warmwasser erzwingen“ in diesem Lauf wirklich gemeldet hat. */
    fun observe(run: Run, status: HeatPumpStatus): Run =
        if (run.forced && !run.forceSeen && status.forceHotWater && status.fetchedAt > run.startedAt) run.copy(forceSeen = true)
        else run

    /** Warmwasser-Stufe zur aktuellen Betriebsart. */
    fun withHotWater(op: Operation): Operation = when (op) {
        Operation.HEAT -> Operation.HEAT_AND_WATER
        Operation.COOL -> Operation.COOL_AND_WATER
        else -> op
    }

    fun decide(
        s: Settings,
        status: HeatPumpStatus?,
        pv: PvReading?,
        run: Run?,
        surplusSince: Long?,
        lastStopAt: Long,
        now: Long,
    ): Decision = when {
        status == null -> Decision.Nothing
        run?.finishedAt != null -> decideRestore(status, run, run.finishedAt)
        run != null -> decideRunning(s, status, run, now)
        else -> decideStart(s, status, pv, surplusSince, lastStopAt, now)
    }

    /** Bei „Warmwasser erzwingen“ kann die Pumpe „nur Warmwasser“ melden, das ist kein Handeingriff. */
    private fun isOurs(run: Run, op: Operation) = op == run.applied || (run.forced && op == Operation.WATER)

    private fun decideRunning(s: Settings, status: HeatPumpStatus, run: Run, now: Long): Decision {
        if (!isOurs(run, status.operation)) {
            // Die Pumpe meldet eine Umstellung erst nach einigen Minuten: so lange nicht als Handeingriff werten
            if (status.fetchedAt - run.startedAt < SETTLE_MS) return Decision.Nothing
            return Decision.Abandon("Betriebsart wurde von Hand auf ${status.operation.label} geändert")
        }
        val tankNow = status.tank?.temperatureNow
        if (tankNow != null && tankNow >= (run.target ?: s.targetTemp)) return Decision.Stop("Warmwasser hat $tankNow °C erreicht")
        if (run.forceSeen && !status.forceHotWater && status.direction != Direction.WATER && !status.defrosting) {
            return Decision.Stop("Wärmepumpe hat Warmwasser beendet" + (tankNow?.let { " ($it °C)" } ?: ""))
        }
        if (now - run.startedAt >= s.safetyLimitMinutes * 60_000L) {
            return Decision.Stop("Ziel nach ${s.safetyLimitMinutes / 60} Stunden nicht erreicht")
        }
        return Decision.Nothing
    }

    private fun decideRestore(status: HeatPumpStatus, run: Run, finishedAt: Long): Decision = when {
        status.fetchedAt - finishedAt < SETTLE_MS -> Decision.Nothing
        status.operation == run.previous -> Decision.Done
        isOurs(run, status.operation) && run.restoreTries < MAX_RESTORE_TRIES -> Decision.Restore
        else -> Decision.Done
    }

    private fun decideStart(
        s: Settings, status: HeatPumpStatus, pv: PvReading?, surplusSince: Long?, lastStopAt: Long, now: Long,
    ): Decision {
        if (!s.enabled || pv == null || surplusSince == null) return Decision.Nothing
        if (now - pv.time > MAX_PV_AGE_MS) return Decision.Nothing
        if (!conditionMet(s, pv)) return Decision.Nothing
        if (pv.time - surplusSince < s.surplusMinutes * 60_000L - TIMER_TOLERANCE_MS) return Decision.Nothing
        if (now - lastStopAt < s.cooldownMinutes * 60_000L) return Decision.Nothing
        if (!status.on || status.holidayTimer || status.faults.isNotEmpty()) return Decision.Nothing
        val tank = status.tank ?: return Decision.Nothing
        val tankNow = tank.temperatureNow ?: return Decision.Nothing
        val target = s.targetTemp.coerceAtMost(tank.heatMax ?: s.targetTemp)
        if (tankNow > target - s.hysteresisK) return Decision.Nothing
        val previous = status.operation
        if (previous == Operation.NONE) return Decision.Nothing
        val minutes = (pv.time - surplusSince) / 60_000
        return Decision.Start(
            previous, withHotWater(previous), target,
            "${surplus(pv).toInt()} W Überschuss seit $minutes min, Batterie ${pv.batterySocPct?.toInt()} %, Speicher $tankNow °C",
        )
    }
}
