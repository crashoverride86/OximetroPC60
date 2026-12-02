package pe.oximetro.pc60

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Curva de medición: SpO2 (eje izquierdo, 70–100 %) y pulso (eje derecho, 40–160 lpm)
 * a lo largo del tiempo. Guarda hasta 10 minutos (1 punto por segundo).
 */
class TrendView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class P(val t: Long, val spo2: Int, val pr: Int)

    private val pts = ArrayList<P>()
    private val maxPts = 600

    private val dp = resources.displayMetrics.density
    private val cSpo2 = Color.parseColor("#4FC3F7")
    private val cPr = Color.parseColor("#FFB74D")

    private val grid = Paint().apply { color = Color.parseColor("#22FFFFFF"); strokeWidth = 1f }
    private val limit90 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88FF5252"); strokeWidth = 1.5f * dp; style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(8 * dp, 6 * dp), 0f)
    }
    private val lineSpo2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cSpo2; strokeWidth = 2.5f * dp; style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val linePr = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cPr; strokeWidth = 2.5f * dp; style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val txtL = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cSpo2; textSize = 10 * dp }
    private val txtR = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cPr; textSize = 10 * dp; textAlign = Paint.Align.RIGHT
    }
    private val txtTime = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#90A4AE"); textSize = 10 * dp; textAlign = Paint.Align.CENTER
    }
    private val txtEmpty = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#78909C"); textSize = 13 * dp; textAlign = Paint.Align.CENTER
    }
    private val path = Path()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun add(spo2: Int, pr: Int) {
        pts.add(P(System.currentTimeMillis(), spo2, pr))
        if (pts.size > maxPts) pts.removeAt(0)
        invalidate()
    }

    fun clear() { pts.clear(); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val left = 30 * dp
        val right = w - 34 * dp
        val top = 8 * dp
        val bottom = h - 18 * dp
        val ch = bottom - top

        // Cuadrícula y escalas
        for (i in 0..3) {
            val y = top + ch * i / 3f
            canvas.drawLine(left, y, right, y, grid)
            val spo2Lbl = 100 - i * 10            // 100, 90, 80, 70
            val prLbl = 160 - i * 40              // 160, 120, 80, 40
            canvas.drawText("$spo2Lbl", 4 * dp, y + 4 * dp, txtL)
            canvas.drawText("$prLbl", w - 4 * dp, y + 4 * dp, txtR)
        }
        // Línea de alerta SpO2 90 %
        val y90 = ySpo2(90, top, ch)
        canvas.drawLine(left, y90, right, y90, limit90)

        if (pts.size < 2) {
            canvas.drawText("La curva aparecerá al medir", (left + right) / 2, (top + bottom) / 2, txtEmpty)
            return
        }

        // Ventana visible: mínimo 60 s, crece hasta 10 min
        val n = pts.size
        val slots = maxOf(60, n)
        val dx = (right - left) / (slots - 1)
        val x0 = right - (n - 1) * dx

        path.reset()
        for (i in 0 until n) {
            val x = x0 + i * dx
            val y = ySpo2(pts[i].spo2, top, ch)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, lineSpo2)

        path.reset()
        for (i in 0 until n) {
            val x = x0 + i * dx
            val y = yPr(pts[i].pr, top, ch)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, linePr)

        // Horas: inicio y fin visibles
        canvas.drawText(fmt.format(Date(pts.first().t)), maxOf(x0, left + 24 * dp), h - 4 * dp, txtTime)
        canvas.drawText(fmt.format(Date(pts.last().t)), right - 24 * dp, h - 4 * dp, txtTime)
    }

    private fun ySpo2(v: Int, top: Float, ch: Float): Float {
        val c = v.coerceIn(70, 100)
        return top + ch * (100 - c) / 30f
    }

    private fun yPr(v: Int, top: Float, ch: Float): Float {
        val c = v.coerceIn(40, 160)
        return top + ch * (160 - c) / 120f
    }
}
