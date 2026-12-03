package pe.oximetro.pc60

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Curva de glucosa de las últimas horas, con la franja objetivo 70–180 mg/dL. */
class GlucoseView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var pts: List<GlucoseReading> = emptyList()
    var hours = 6

    private val dp = resources.displayMetrics.density
    private val band = Paint().apply { color = Color.parseColor("#1A00E676") }
    private val grid = Paint().apply { color = Color.parseColor("#22FFFFFF"); strokeWidth = 1f }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E1BEE7"); strokeWidth = 2.5f * dp
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#90A4AE"); textSize = 10 * dp }
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#78909C"); textSize = 13 * dp; textAlign = Paint.Align.CENTER
    }
    private val path = Path()
    private val fmt = SimpleDateFormat("HH:mm", Locale.US)

    fun setData(data: List<GlucoseReading>) { pts = data; invalidate() }

    private val minV = 40f
    private val maxV = 350f

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val left = 30 * dp; val right = w - 6 * dp; val top = 6 * dp; val bottom = h - 16 * dp
        fun y(v: Float) = bottom - (v.coerceIn(minV, maxV) - minV) / (maxV - minV) * (bottom - top)

        canvas.drawRect(left, y(180f), right, y(70f), band)
        for (v in listOf(70, 180, 250)) {
            canvas.drawLine(left, y(v.toFloat()), right, y(v.toFloat()), grid)
            canvas.drawText("$v", 2 * dp, y(v.toFloat()) + 4 * dp, txt)
        }

        val now = System.currentTimeMillis()
        val start = now - hours * 3_600_000L
        val vis = pts.filter { it.time >= start }
        if (vis.isEmpty()) {
            canvas.drawText("Sin datos del sensor de glucosa", (left + right) / 2, (top + bottom) / 2, empty)
            return
        }
        fun x(t: Long) = left + (t - start).toFloat() / (now - start) * (right - left)

        path.reset()
        vis.forEachIndexed { i, r ->
            val px = x(r.time); val py = y(r.mgdl.toFloat())
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        canvas.drawPath(path, line)
        val last = vis.last()
        dot.color = Color.parseColor(GlucoseStore.color(last.mgdl))
        canvas.drawCircle(x(last.time), y(last.mgdl.toFloat()), 4 * dp, dot)

        canvas.drawText(fmt.format(Date(start)), left, h - 3 * dp, txt)
        val endTxt = fmt.format(Date(now))
        canvas.drawText(endTxt, right - txt.measureText(endTxt), h - 3 * dp, txt)
    }
}
