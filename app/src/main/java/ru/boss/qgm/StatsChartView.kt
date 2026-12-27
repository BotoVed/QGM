package ru.boss.qgm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Горизонтальная бар-чарт статистики сцен: строка на сцену (label «01»,
 * скруглённый бар пропорционально времени, время справа).
 * Цвета: gold — пройдена, gold-soft + рамка — текущая, dim — не начата.
 */
class StatsChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class Row(val label: String, val timeMs: Long, val state: Int)

    private val rows = mutableListOf<Row>()
    private var maxTimeMs = 0L

    private val STATE_DONE = 0
    private val STATE_CURRENT = 1
    private val STATE_IDLE = 2

    private val dp = context.resources.displayMetrics.density
    private val barH = (20 * dp).toInt()
    private val rowGap = (10 * dp).toInt()
    private val stubW = 4 * dp
    private val labelW = 26 * dp
    private val timeW = 52 * dp
    private val barRadius = 6 * dp

    private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
    }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * dp
        color = Color.parseColor("#8D99A6")
    }
    private val paintBarText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10.5f * dp
        color = Color.parseColor("#241D0C")
    }

    /** Обновить данные: порядок сценах задаёт список пар (label, время, статус). */
    fun update(labels: List<String>, times: List<Long>, states: List<Int>) {
        rows.clear()
        for (i in labels.indices) {
            rows.add(Row(labels[i], times[i], states[i]))
        }
        maxTimeMs = times.maxOrNull() ?: 0L
        requestLayout()
        invalidate()
    }

    private fun contentHeight(): Int =
        paddingTop + paddingBottom + rows.size * barH + (rows.size.coerceAtLeast(1) - 1) * rowGap

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, contentHeight().coerceAtLeast(barH))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        var y = paddingTop.toFloat()
        val barLeft = labelW
        val barRight = w - timeW - paddingLeft

        for (r in rows) {
            // label «01»
            paintText.textAlign = Paint.Align.LEFT
            paintText.color = Color.parseColor(if (r.state == STATE_IDLE) "#5E6B78" else "#9FABB8")
            canvas.drawText(r.label, paddingLeft.toFloat(), y + barH * 0.72f, paintText)

            val availW = (barRight - barLeft).coerceAtLeast(stubW)
            val frac = if (maxTimeMs <= 0L) 0f else (r.timeMs.toFloat() / maxTimeMs)
            val barW = if (r.timeMs <= 0L) stubW else (availW * frac).coerceAtLeast(stubW)

            when (r.state) {
                STATE_DONE -> {
                    paintFill.color = Color.parseColor("#E2B763")
                    canvas.drawRoundRect(
                        RectF(barLeft, y, barLeft + barW, y + barH), barRadius, barRadius, paintFill)
                }
                STATE_CURRENT -> {
                    paintFill.color = Color.parseColor("#3DE2B763")
                    canvas.drawRoundRect(
                        RectF(barLeft, y, barLeft + barW, y + barH), barRadius, barRadius, paintFill)
                    paintStroke.color = Color.parseColor("#61E2B763")
                    canvas.drawRoundRect(
                        RectF(barLeft, y, barLeft + availW.coerceAtLeast(stubW), y + barH),
                        barRadius, barRadius, paintStroke)
                }
                else -> {
                    paintFill.color = Color.parseColor("#26303A")
                    canvas.drawRoundRect(
                        RectF(barLeft, y, barLeft + barW, y + barH), barRadius, barRadius, paintFill)
                }
            }

            // время справа
            paintText.textAlign = Paint.Align.RIGHT
            paintText.color = Color.parseColor(if (r.state == STATE_IDLE) "#5E6B78" else "#E9EDF2")
            val txt = fmtShort(r.timeMs)
            canvas.drawText(txt, w - paddingRight.toFloat(), y + barH * 0.72f, paintText)

            // «0:00» внутри пустого текущего бара не рисуем — время справа уже есть
            y += barH + rowGap
        }
    }

    private fun fmtShort(ms: Long): String {
        val s = ms / 1000
        val h = s / 3600
        val m = (s / 60) % 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }
}
