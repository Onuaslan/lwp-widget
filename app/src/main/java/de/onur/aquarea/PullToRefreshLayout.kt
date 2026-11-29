package de.onur.aquarea

import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Ziehen zum Aktualisieren: Ist die Seite ganz oben und man zieht noch einmal nach unten, kommt ein
 * Hinweis, und beim Loslassen (weit genug gezogen) wird aktualisiert. Ohne AndroidX, deshalb selbst gebaut.
 */
class PullToRefreshLayout(
    context: Context,
    private val scroll: ScrollView,
    private val onRefresh: () -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val hintHeight = (56 * density).toInt()
    private val threshold = 72 * density
    private val maxPull = 130 * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val hint = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 14f
        setTextColor(0xFF8FB3B8.toInt())
        alpha = 0f
    }
    private var startY = 0f
    private var pulling = false
    private var refreshing = false

    init {
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, hintHeight))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startY = e.y; pulling = false }
            MotionEvent.ACTION_MOVE ->
                if (!refreshing && !scroll.canScrollVertically(-1) && e.y - startY > touchSlop) pulling = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pulling = false
        }
        return pulling
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!pulling) return super.onTouchEvent(e)
        val pull = ((e.y - startY - touchSlop) * 0.5f).coerceIn(0f, maxPull)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                scroll.translationY = pull
                hint.alpha = (pull / threshold).coerceAtMost(1f)
                hint.text = if (pull >= threshold) "Loslassen zum Aktualisieren" else "Zum Aktualisieren ziehen"
            }
            MotionEvent.ACTION_UP -> {
                pulling = false
                if (pull >= threshold) {
                    setRefreshing(true)
                    onRefresh()
                } else reset()
            }
            MotionEvent.ACTION_CANCEL -> { pulling = false; reset() }
        }
        return true
    }

    /** Zeigt „Aktualisiere …“, solange geladen wird; mit false wieder zurück an den Rand. */
    fun setRefreshing(value: Boolean) {
        refreshing = value
        if (value) {
            hint.text = "Aktualisiere …"
            hint.animate().alpha(1f).setDuration(120).start()
            scroll.animate().translationY(hintHeight.toFloat()).setDuration(160).start()
        } else reset()
    }

    private fun reset() {
        hint.animate().alpha(0f).setDuration(200).start()
        scroll.animate().translationY(0f).setDuration(200).start()
    }
}
