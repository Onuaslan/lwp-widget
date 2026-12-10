package de.onur.aquarea

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import de.onur.aquarea.api.DayConsumption
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Zeichnet das Stunden-Balkendiagramm im Stil des Comfort-Cloud-Monitors (Ansicht „Tag“). */
object ChartRenderer {
    const val COLOR_HOT_WATER = 0xFFFF7A6B.toInt()
    const val COLOR_HEAT = 0xFFFFB347.toInt()
    const val COLOR_COOL = 0xFF5AB8FF.toInt()
    private const val COLOR_GRID = 0x1FFFFFFF.toInt()
    private const val COLOR_AXIS_TEXT = 0xFF9FB8BC.toInt()
    private const val COLOR_SMALL_TEXT = 0xFF8FB3B8.toInt()
    const val COLOR_TEMP = 0xFFEAF6F6.toInt()
    private const val COLOR_EMPTY = 0x14FFFFFF.toInt()

    /**
     * @param density Bildschirmdichte (dp → px)
     * @param currentHour bei „heute“ die aktuelle Stunde; spätere Stunden bleiben leer
     */
    fun render(day: DayConsumption?, widthPx: Int, heightPx: Int, density: Float, currentHour: Int? = null): Bitmap {
        val w = max(widthPx, 100)
        val h = max(heightPx, 60)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        fun dp(v: Float) = v * density

        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_SMALL_TEXT; textSize = dp(9f) }
        val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_AXIS_TEXT; textSize = dp(11f); textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val grid = Paint().apply { color = COLOR_GRID; strokeWidth = max(1f, dp(0.8f)) }

        val hours = day?.hours.orEmpty()
        val temps = hours.mapNotNull { h -> h.outdoorTemp?.let { h.hour to it } }

        // Ränder: links Platz für Achsenwerte, oben für "kWh", unten für Stunden, rechts ggf. für °C
        val left = dp(26f)
        val right = w - if (temps.isNotEmpty()) dp(24f) else dp(6f)
        val top = dp(16f)
        val bottom = h - dp(20f)

        c.drawText("kWh", left, top - dp(5f), small.apply { textSize = dp(10f) })
        small.textSize = dp(10f)

        val maxValue = hours.maxOfOrNull { it.total } ?: 0.0
        val (yMax, step) = scale(maxValue)

        // Gitterlinien + Achsenwerte
        // bei wenig Höhe nur jeden 2. (3. …) Wert beschriften, damit sich nichts überlappt
        val stepPx = (step / yMax * (bottom - top)).toFloat()
        val labelEvery = if (stepPx >= dp(12f)) 1 else kotlin.math.ceil(dp(12f) / stepPx).toInt()
        var v = 0.0
        var index = 0
        while (v <= yMax + 1e-9) {
            val y = (bottom - (v / yMax) * (bottom - top)).toFloat()
            c.drawLine(left, y, right, y, grid)
            val label = when {
                step < 0.5 -> String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
                step < 1 -> String.format(java.util.Locale.US, "%.1f", v).removeSuffix(".0")
                else -> v.toInt().toString()
            }
            small.textAlign = Paint.Align.RIGHT
            if (index++ % labelEvery == 0) c.drawText(label, left - dp(5f), y + dp(3.5f), small)
            small.textAlign = Paint.Align.LEFT
            v += step
        }

        // Balken
        val slot = (right - left) / 24f
        val barW = min(slot * 0.68f, dp(14f))
        val radius = barW / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (hour in 0..23) {
            val cx = left + slot * hour + slot / 2f
            val item = hours.getOrNull(hour)
            val total = item?.total ?: 0.0
            if (total <= 0.0) continue
            val totalTop = (bottom - (total / yMax) * (bottom - top)).toFloat()
            val bar = RectF(cx - barW / 2, totalTop, cx + barW / 2, bottom)

            // Balken auf seine Form zuschneiden (oben abgerundet), dann Segmente stapeln:
            // unten Warmwasser, darüber Heizen, oben Kühlen – wie in der Panasonic-App.
            val clip = Path().apply {
                addRoundRect(bar, floatArrayOf(radius, radius, radius, radius, dp(1.5f), dp(1.5f), dp(1.5f), dp(1.5f)), Path.Direction.CW)
            }
            c.save()
            c.clipPath(clip)
            var y = bottom
            val segments = listOf(item!!.hotWater to COLOR_HOT_WATER, item.heat to COLOR_HEAT, item.cool to COLOR_COOL)
            for ((value, color) in segments) {
                if (value <= 0) continue
                val segH = (value / yMax * (bottom - top)).toFloat()
                paint.color = color
                c.drawRect(bar.left, y - segH, bar.right, y, paint)
                // feine weiße Trennlinie zwischen Segmenten
                y -= segH
                if (y > totalTop + 1) {
                    paint.color = 0xFF132B31.toInt()
                    c.drawRect(bar.left, y - dp(0.6f), bar.right, y + dp(0.6f), paint)
                }
            }
            c.restore()
        }
        // Außentemperatur als schwarze Linie mit eigener Skala rechts (wie in der Panasonic-App)
        if (temps.isNotEmpty()) {
            val (tMin, tMax) = tempScale(temps.map { it.second })
            fun ty(t: Double) = (bottom - (t - tMin) / (tMax - tMin) * (bottom - top)).toFloat()
            val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = COLOR_TEMP; style = Paint.Style.STROKE; strokeWidth = dp(1.6f)
                strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
            }
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_TEMP }
            val path = Path()
            var lastHour = -2
            for ((hour, t) in temps.sortedBy { it.first }) {
                val x = left + slot * hour + slot / 2f
                // Lücken (fehlende Stunden) nicht verbinden
                if (hour == lastHour + 1) path.lineTo(x, ty(t)) else path.moveTo(x, ty(t))
                c.drawCircle(x, ty(t), dp(1.6f), dot)
                lastHour = hour
            }
            c.drawPath(path, line)
            val tl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_SMALL_TEXT; textSize = dp(10f); textAlign = Paint.Align.LEFT }
            c.drawText("°C", right + dp(4f), top - dp(5f), tl)
            c.drawText(fmtTemp(tMax), right + dp(4f), top + dp(3.5f), tl)
            c.drawText(fmtTemp(tMin), right + dp(4f), bottom + dp(3.5f), tl)
        }

        if (currentHour != null && hours.all { it.total <= 0.0 }) {
            c.drawText("Noch keine Verbrauchsdaten", (left + right) / 2, (top + bottom) / 2, axis)
        }

        // Stunden-Beschriftung 0, 2, … 22. Bei wenig Platz von rechts gezählt (2, 6, … 22 bzw. 4, 10, 16, 22),
        // damit die letzte Stunde 22 immer unten rechts steht.
        val labelStep = when {
            slot * 2 >= axis.measureText("22") + dp(6f) -> 2
            slot * 4 >= axis.measureText("22") + dp(6f) -> 4
            else -> 6
        }
        for (hour in 22 downTo 0 step labelStep) {
            val cx = left + slot * hour + slot / 2f
            c.drawText(hour.toString(), cx, h - dp(5f), axis)
        }
        return bmp
    }

    /** Temperaturskala: auf 5 °C gerundet, mindestens 15 °C Spanne. */
    internal fun tempScale(values: List<Double>): Pair<Double, Double> {
        // etwas Luft oben/unten und mindestens 15 °C Spanne, damit die Linie nicht übertrieben steil wirkt
        var lo = kotlin.math.floor((values.min() - 2) / 5) * 5
        var hi = ceil((values.max() + 2) / 5) * 5
        if (hi - lo < 15) { val mid = (lo + hi) / 2; lo = kotlin.math.floor((mid - 7.5) / 5) * 5; hi = lo + 15 }
        return lo to hi
    }

    private fun fmtTemp(t: Double) = t.toInt().toString()

    /** Achsenmaximum und Schrittweite: 2–4 „schöne“ Schritte, damit die Balken die Höhe gut nutzen. */
    internal fun scale(maxValue: Double): Pair<Double, Double> {
        if (maxValue <= 0.0) return 2.0 to 1.0
        for (step in listOf(0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 50.0)) {
            val steps = ceil(maxValue * 1.05 / step)
            if (steps <= 4) return (maxOf(steps, 2.0) * step) to step
        }
        return ceil(maxValue / 100) * 100 to 100.0
    }

    /**
     * Wochen- oder Monatsansicht: ein gestapelter Balken pro Tag, dahinter gestrichelt der Wert der
     * Vergleichsperiode (Vorwoche bzw. Vorjahr). Der heutige Tag ist umrandet.
     */
    fun renderBars(bars: List<Bar>, widthPx: Int, heightPx: Int, density: Float): Bitmap {
        val w = max(widthPx, 100)
        val h = max(heightPx, 60)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        fun dp(v: Float) = v * density
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_SMALL_TEXT; textSize = dp(10f) }
        val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_AXIS_TEXT; textSize = dp(11f); textAlign = Paint.Align.CENTER }
        val grid = Paint().apply { color = COLOR_GRID; strokeWidth = max(1f, dp(0.8f)) }
        val left = dp(26f)
        val right = w - dp(4f)
        val top = dp(16f)
        val bottom = h - dp(20f)
        c.drawText("kWh", left, top - dp(5f), small)

        val maxValue = bars.maxOfOrNull { max(it.total, it.ghost ?: 0.0) } ?: 0.0
        val (yMax, step) = scale(maxValue)
        val stepPx = (step / yMax * (bottom - top)).toFloat()
        val labelEvery = if (stepPx >= dp(12f)) 1 else ceil(dp(12f) / stepPx).toInt()
        var v = 0.0
        var index = 0
        small.textAlign = Paint.Align.RIGHT
        while (v <= yMax + 1e-9) {
            val y = (bottom - (v / yMax) * (bottom - top)).toFloat()
            c.drawLine(left, y, right, y, grid)
            val label = if (step < 1) String.format(java.util.Locale.US, "%.1f", v).removeSuffix(".0") else v.toInt().toString()
            if (index++ % labelEvery == 0) c.drawText(label, left - dp(5f), y + dp(3.5f), small)
            v += step
        }

        val n = max(bars.size, 1)
        val slot = (right - left) / n
        val barW = min(slot * 0.66f, dp(26f))
        val radius = min(barW / 2f, dp(5f))
        fun y(value: Double) = (bottom - (value / yMax) * (bottom - top)).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val ghostFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x12FFFFFF }
        val ghostLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x80FFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = max(1f, dp(0.9f))
            pathEffect = android.graphics.DashPathEffect(floatArrayOf(dp(2.5f), dp(2f)), 0f)
        }
        val todayLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x59FFFFFF; style = Paint.Style.STROKE; strokeWidth = max(1f, dp(1f)) }
        bars.forEachIndexed { i, b ->
            val cx = left + slot * i + slot / 2f
            b.ghost?.takeIf { it > 0 }?.let { g ->
                val r = RectF(cx - barW / 2 - dp(0.5f), y(g), cx + barW / 2 + dp(0.5f), bottom)
                c.drawRoundRect(r, radius, radius, ghostFill)
                c.drawRoundRect(r, radius, radius, ghostLine)
            }
            if (b.total > 0) {
                val bar = RectF(cx - barW / 2, y(b.total), cx + barW / 2, bottom)
                val clip = Path().apply {
                    addRoundRect(bar, floatArrayOf(radius, radius, radius, radius, dp(1.5f), dp(1.5f), dp(1.5f), dp(1.5f)), Path.Direction.CW)
                }
                c.save()
                c.clipPath(clip)
                var yy = bottom
                for ((value, color) in listOf(b.hotWater to COLOR_HOT_WATER, b.heat to COLOR_HEAT, b.cool to COLOR_COOL)) {
                    if (value <= 0) continue
                    val segH = (value / yMax * (bottom - top)).toFloat()
                    paint.color = color
                    c.drawRect(bar.left, yy - segH, bar.right, yy, paint)
                    yy -= segH
                }
                c.restore()
            }
            if (b.highlight) {
                c.drawRoundRect(RectF(cx - barW / 2 - dp(2.5f), top - dp(3f), cx + barW / 2 + dp(2.5f), bottom + dp(2f)), dp(4f), dp(4f), todayLine)
            }
            b.label?.let { c.drawText(it, cx, h - dp(5f), axis) }
        }
        if (bars.all { it.total <= 0 && (it.ghost ?: 0.0) <= 0 }) {
            c.drawText("Noch keine Verbrauchsdaten", (left + right) / 2, (top + bottom) / 2, axis)
        }
        return bmp
    }
}
