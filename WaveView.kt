package pe.oximetro.pc60

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/** Dibuja la onda de pulso (pletismografía) desplazándose a la izquierda. */
class WaveView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val capacity = 300
    private val data = IntArray(capacity)
    private var count = 0
    private var head = 0

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00BFA5")
        strokeWidth = 5f
        style = Paint.Style.STROKE
    }
    private val path = Path()
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#78909C")
        textSize = 13 * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }

    fun add(samples: IntArray) {
        for (s in samples) {
            data[head] = s
            head = (head + 1) % capacity
            if (count < capacity) count++
        }
        invalidate()
    }

    fun clear() { count = 0; head = 0; invalidate() }

    override fun onDraw(canvas: Canvas) {
        if (count < 2) {
            canvas.drawText("Onda de pulso: esperando señal", width / 2f, height / 2f, empty)
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        val dx = w / (capacity - 1)
        path.reset()
        val first = (head - count + capacity) % capacity
        for (i in 0 until count) {
            val v = data[(first + i) % capacity]
            val x = (capacity - count + i) * dx
            val y = h - (v / 127f) * (h * 0.9f) - h * 0.05f
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
    }
}
