package de.onur.aquarea.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Signal der PV-App → Warmwasser: reine Logik (ohne Android), damit sie testbar ist.
 *
 * Überschuss und Akkustand prüft die PV-App. Hier wird nur verhindert, dass ein wiederholtes Signal die
 * Wärmepumpe unnötig neu startet, denn häufiges Ein- und Ausschalten schadet ihr.
 */
object HotWaterRule {
    /** So viel kälter als das Warmwasser-Soll muss der Speicher mindestens sein. */
    const val MIN_GAP_K = 5

    /** Stand des Schalters aus den Einstellungen der Vorversion (JSON), damit er nach dem Update erhalten bleibt. */
    fun enabledInOldSettings(json: String?): Boolean = runCatching {
        Json.parseToJsonElement(json.orEmpty()).jsonObject["enabled"]?.jsonPrimitive?.booleanOrNull
    }.getOrNull() ?: false

    /** Grund, das Signal zu übergehen, oder null = einschalten (auch bei unbekanntem Status). */
    fun skipReason(status: HeatPumpStatus?): String? {
        if (status == null) return null
        if (status.forceHotWater) return "Warmwasser läuft bereits"
        val now = status.tank?.temperatureNow ?: return null
        val set = status.tank.heatSet ?: return null
        return if (now > set - MIN_GAP_K) "Speicher ist schon warm ($now °C, Soll $set °C)" else null
    }
}
