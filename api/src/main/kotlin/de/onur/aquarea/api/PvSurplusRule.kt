package de.onur.aquarea.api

import kotlinx.serialization.Serializable

/**
 * PV-Überschuss → Warmwasser: reine Entscheidungslogik (ohne Android), damit sie testbar ist.
 *
 * Ablauf:
 * - Überschuss ≥ [Settings.startSurplusW] und Speicher ≤ Ziel − Hysterese → Warmwasser einschalten.
 *   Vorher wird die Betriebsart gemerkt (z. B. Heizen), eingeschaltet wird die passende Stufe mit
 *   Warmwasser (Heizen → Heizen + WW, Kühlen → Kühlen + WW).
 * - Speicher ≥ Ziel → sofort zurück zur gemerkten Betriebsart.
 * - Netzbezug/Batterie-Entladung ≥ [Settings.stopDrawW], keine frischen PV-Werte oder
 *   Höchstlaufzeit erreicht → zurück, aber erst nach der Mindestlaufzeit (gegen Hin- und Herschalten).
 * - Hat jemand die Betriebsart während des Laufs von Hand geändert, wird nichts zurückgestellt.
 */
object PvSurplusRule {

    @Serializable
    data class Settings(
        val enabled: Boolean = false,
        /** Ab so viel Überschuss (Einspeisung, ggf. plus Batterieladung) wird eingeschaltet. */
        val startSurplusW: Int = 1500,
        /** Ab so viel Netzbezug plus Batterie-Entladung wird (nach der Mindestlaufzeit) abgeschaltet. */
        val stopDrawW: Int = 500,
        /** Warmwasser-Ziel: bei dieser Speichertemperatur ist Schluss. */
        val targetTemp: Int = 55,
        /** Eingeschaltet wird nur, wenn der Speicher mindestens so viel kälter als das Ziel ist. */
        val hysteresisK: Int = 5,
        val minRunMinutes: Int = 20,
        val maxRunMinutes: Int = 180,
        /** Pause nach einem Lauf, bevor wieder eingeschaltet werden darf. */
        val cooldownMinutes: Int = 30,
        /** Batterieladung zählt als Überschuss, sobald die Batterie mindestens so voll ist (%). 101 = nie. */
        val batteryFullPct: Int = 90,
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
    )

    sealed class Decision {
        object Nothing : Decision()
        data class Start(val previous: Operation, val applied: Operation, val reason: String) : Decision()
        data class Stop(val reason: String) : Decision()
        /** Betriebsart wurde von Hand geändert: Automatik beendet, nichts zurückstellen. */
        data class Abandon(val reason: String) : Decision()
    }

    /** PV-Werte gelten so lange als aktuell (PV-App ruft alle 15 Minuten ab, plus Puffer). */
    const val MAX_PV_AGE_MS = 40 * 60_000L

    /** So lange nach dem Einschalten zählt eine abweichende Betriebsart noch nicht als Handeingriff. */
    const val SETTLE_MS = 5 * 60_000L

    fun available(s: Settings, pv: PvReading): Double {
        val feedIn = -(pv.gridW ?: 0.0)
        val battery = pv.batteryW ?: 0.0
        val soc = pv.batterySocPct
        val batteryCounts = battery > 0 && soc != null && soc >= s.batteryFullPct
        return feedIn + if (batteryCounts) battery else 0.0
    }

    fun draw(pv: PvReading): Double =
        (pv.gridW ?: 0.0).coerceAtLeast(0.0) + (-(pv.batteryW ?: 0.0)).coerceAtLeast(0.0)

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
        lastStopAt: Long,
        now: Long,
    ): Decision {
        val tankNow = status?.tank?.temperatureNow
        if (run != null) {
            if (!s.enabled) return Decision.Stop("Automatik ausgeschaltet")
            if (status == null) return Decision.Nothing
            if (status.operation != run.applied) {
                // Die Pumpe meldet eine Umstellung erst nach einigen Minuten: so lange nicht als Handeingriff werten
                if (status.fetchedAt - run.startedAt < SETTLE_MS) return Decision.Nothing
                return Decision.Abandon("Betriebsart wurde von Hand auf ${status.operation.label} geändert")
            }
            if (tankNow != null && tankNow >= s.targetTemp) return Decision.Stop("Warmwasser hat $tankNow °C erreicht")
            val runMin = (now - run.startedAt) / 60_000
            if (runMin >= s.maxRunMinutes) return Decision.Stop("Höchstlaufzeit ${s.maxRunMinutes} min erreicht")
            if (runMin < s.minRunMinutes) return Decision.Nothing
            if (pv == null || now - pv.time > MAX_PV_AGE_MS) return Decision.Stop("Keine aktuellen PV-Werte")
            val d = draw(pv)
            if (d >= s.stopDrawW) return Decision.Stop("Kein Überschuss mehr (${d.toInt()} W aus Netz/Batterie)")
            return Decision.Nothing
        }

        if (!s.enabled || status == null || pv == null) return Decision.Nothing
        if (now - pv.time > MAX_PV_AGE_MS) return Decision.Nothing
        if (now - lastStopAt < s.cooldownMinutes * 60_000L) return Decision.Nothing
        if (!status.on || status.holidayTimer || status.faults.isNotEmpty() || status.tank == null) return Decision.Nothing
        if (tankNow == null || tankNow > s.targetTemp - s.hysteresisK) return Decision.Nothing
        val previous = status.operation
        if (previous == Operation.NONE) return Decision.Nothing
        val avail = available(s, pv)
        if (avail < s.startSurplusW) return Decision.Nothing
        return Decision.Start(previous, withHotWater(previous), "${avail.toInt()} W Überschuss, Speicher $tankNow °C")
    }
}
