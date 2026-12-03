package pe.oximetro.pc60

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/** Una lectura del monitor continuo de glucosa (CGM). */
data class GlucoseReading(
    val time: Long,
    val mgdl: Int,
    val rate: Float?,      // mg/dL por minuto (puede faltar)
    val sensor: String?,
)

/**
 * Recibe la glucosa que envía JugglucoNG (o Juggluco) con el broadcast estándar
 * "glucodata.Minute". JugglucoNG lee el sensor Yuwell Anytime 5 (CT-5) por Bluetooth
 * y reenvía cada valor a las apps elegidas en su menú de intercambio de datos.
 *
 * Así ASISMED no necesita descifrar el protocolo del sensor.
 */
class GlucoseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val b = intent.extras ?: return
        val mgdl = b.getInt("glucodata.Minute.mgdl", -1)
        if (mgdl !in 20..600) return
        val rate = b.getFloat("glucodata.Minute.Rate", Float.NaN).takeIf { !it.isNaN() }
        val time = b.getLong("glucodata.Minute.Time", System.currentTimeMillis())
        val r = GlucoseReading(time, mgdl, rate, b.getString("glucodata.Minute.SerialNumber"))
        GlucoseStore.add(context.applicationContext, r)
    }

    companion object {
        const val ACTION = "glucodata.Minute"
    }
}

/** Guarda las últimas 24 h de glucosa y avisa a la pantalla. */
object GlucoseStore {
    private const val PREF = "asismed_glucosa"
    private const val MAX = 600 // ~24 h a una lectura cada 3 min
    private val main = Handler(Looper.getMainLooper())
    private val readings = ArrayList<GlucoseReading>()
    private var loaded = false
    var listener: ((GlucoseReading) -> Unit)? = null

    @Synchronized
    fun all(c: Context): List<GlucoseReading> { load(c); return readings.toList() }

    @Synchronized
    fun add(c: Context, r: GlucoseReading) {
        load(c)
        if (readings.any { it.time == r.time }) return
        readings.add(r)
        readings.sortBy { it.time }
        val cutoff = System.currentTimeMillis() - 24 * 3_600_000L
        readings.removeAll { it.time < cutoff }
        while (readings.size > MAX) readings.removeAt(0)
        save(c)
        main.post { listener?.invoke(r) }
    }

    private fun load(c: Context) {
        if (loaded) return
        loaded = true
        val txt = c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("g", "") ?: ""
        for (line in txt.split("\n")) {
            val f = line.split(",")
            if (f.size < 2) continue
            try {
                readings.add(GlucoseReading(f[0].toLong(), f[1].toInt(),
                    f.getOrNull(2)?.toFloatOrNull(), f.getOrNull(3)?.ifEmpty { null }))
            } catch (_: Exception) {}
        }
    }

    private fun save(c: Context) {
        val txt = readings.joinToString("\n") { "${it.time},${it.mgdl},${it.rate ?: ""},${it.sensor ?: ""}" }
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("g", txt).apply()
    }

    /** Flecha de tendencia según la velocidad de cambio. */
    fun arrow(rate: Float?): String = when {
        rate == null -> ""
        rate >= 2f -> "⇈"
        rate >= 1f -> "↑"
        rate >= 0.5f -> "↗"
        rate <= -2f -> "⇊"
        rate <= -1f -> "↓"
        rate <= -0.5f -> "↘"
        else -> "→"
    }

    /** Color según el rango (objetivo habitual 70–180 mg/dL). */
    fun color(mgdl: Int): String = when {
        mgdl < 54 -> "#D50000"
        mgdl < 70 -> "#FF5252"
        mgdl <= 180 -> "#00E676"
        mgdl <= 250 -> "#FFD740"
        else -> "#FF9100"
    }
}
