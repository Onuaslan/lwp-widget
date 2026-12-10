package de.onur.aquarea

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import de.onur.aquarea.api.DailyStat
import de.onur.aquarea.api.HeatingAnalysis
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * Streudiagramm Außentemperatur (x) gegen Heizverbrauch pro Tag (y), mit Näherungsgerade und
 * markierter Heizgrenze. Jüngere Tage sind kräftiger gezeichnet.
 */
object AnalysisChart {
    fun render(stats: List<DailyStat>, analysis: HeatingAnalysis?, widthPx: Int, heightPx: Int, density: Float): Bitmap {
        val w = max(widthPx, 200)
        val h = max(heightPx, 120)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        fun dp(v: Float) = v * density
        val pts = stats.filter { it.outdoorTemp != null }.sortedBy { it.date }
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8FB3B8.toInt(); textSize = dp(11f) }
        val grid = Paint().apply { color = 0x1FFFFFFF; strokeWidth = max(1f, dp(0.8f)) }
        val left = dp(34f)
        val right = w - dp(10f)
        val top = dp(18f)
        val bottom = h - dp(28f)

        if (pts.isEmpty()) {
            small.textAlign = Paint.Align.CENTER
            c.drawText("Noch keine Tage mit Außentemperatur", w / 2f, h / 2f, small)
            return bmp
        }
        val temps = pts.map { it.outdoorTemp!! }
        var xMin = floor(temps.min() / 5) * 5
        var xMax = ceil(temps.max() / 5) * 5
        analysis?.heatingLimit?.takeIf { it in -20.0..25.0 }?.let { xMax = max(xMax, ceil(it / 5) * 5) }
        if (xMax - xMin < 10) xMax = xMin + 10
        val yTop = max(5.0, pts.maxOf { it.heat })
        val (yMax, yStep) = ChartRenderer.scale(yTop)
        fun x(t: Double) = (left + (t - xMin) / (xMax - xMin) * (right - left)).toFloat()
        fun y(v: Double) = (bottom - v / yMax * (bottom - top)).toFloat()

        // Gitter und Achsen
        small.textAlign = Paint.Align.RIGHT
        var v = 0.0
        while (v <= yMax + 1e-9) {
            c.drawLine(left, y(v), right, y(v), grid)
            c.drawText(if (yStep < 1) "%.1f".format(v) else v.toInt().toString(), left - dp(5f), y(v) + dp(4f), small)
            v += yStep
        }
        small.textAlign = Paint.Align.CENTER
        var t = xMin
        while (t <= xMax + 1e-9) {
            c.drawLine(x(t), top, x(t), bottom, grid)
            c.drawText("${t.toInt()}°", x(t), bottom + dp(15f), small)
            t += 5
        }
        small.textAlign = Paint.Align.LEFT
        c.drawText("kWh Heizen pro Tag", left, top - dp(6f), small)
        small.textAlign = Paint.Align.RIGHT
        c.drawText("Außentemperatur", right, h - dp(2f), small)

        // Punkte
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        pts.forEachIndexed { i, s ->
            val age = (pts.size - 1 - i).toFloat() / max(1, pts.size - 1)
            dot.color = ChartRenderer.COLOR_HEAT
            dot.alpha = (255 * (1f - 0.6f * age)).toInt()
            c.drawCircle(x(s.outdoorTemp!!), y(s.heat), dp(4f), dot)
        }

        // Näherungsgerade und Heizgrenze
        if (analysis != null) {
            val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEAF6F6.toInt(); strokeWidth = dp(1.8f) }
            val x0 = xMin
            val x1 = analysis.heatingLimit?.coerceIn(xMin, xMax) ?: xMax
            c.drawLine(x(x0), y(analysis.heatAt(x0).coerceAtMost(yMax)), x(x1), y(analysis.heatAt(x1)), line)
            analysis.heatingLimit?.takeIf { it in xMin..xMax }?.let { limit ->
                val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF8FD9D0.toInt(); strokeWidth = dp(1.2f); style = Paint.Style.STROKE
                    pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
                }
                c.drawLine(x(limit), top, x(limit), bottom, dash)
                val lbl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8FD9D0.toInt(); textSize = dp(11f); textAlign = Paint.Align.RIGHT }
                c.drawText("Heizgrenze ≈ ${"%.0f".format(limit)}°", x(limit) - dp(4f), top + dp(12f), lbl)
            }
        }
        return bmp
    }
}
