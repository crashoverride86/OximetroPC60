package pe.oximetro.pc60

import java.util.Calendar

/** Una medición de presión arterial. */
data class BpReading(
    val time: Long,
    val sys: Int,
    val dia: Int,
    val map: Int?,
    val pulse: Int?,
    val irregular: Boolean,
    val movement: Boolean,
    val cuffLoose: Boolean,
)

/**
 * Decodificador del estándar Bluetooth de presión arterial (Blood Pressure Service 0x1810).
 *  - 0x2A35 Blood Pressure Measurement (resultado final, por "indicate")
 *  - 0x2A36 Intermediate Cuff Pressure (presión del brazalete mientras infla)
 *
 * Formato 2A35: flags | sistólica | diastólica | presión media | [fecha 7 bytes] | [pulso] | [usuario] | [estado]
 * Los valores vienen como SFLOAT IEEE-11073 de 16 bits.
 */
object BloodPressure {

    val SERVICE = "00001810"
    val MEASUREMENT = "00002a35"
    val CUFF = "00002a36"

    fun parseMeasurement(b: ByteArray): BpReading? {
        if (b.size < 7) return null
        val flags = u8(b, 0)
        val kPa = flags and 0x01 != 0
        var i = 1
        var sys = sfloat(b, i); i += 2
        var dia = sfloat(b, i); i += 2
        var map = sfloat(b, i); i += 2

        var time = System.currentTimeMillis()
        if (flags and 0x02 != 0 && b.size >= i + 7) {
            val year = u8(b, i) or (u8(b, i + 1) shl 8)
            if (year in 2000..2099) {
                val c = Calendar.getInstance()
                c.set(year, u8(b, i + 2) - 1, u8(b, i + 3), u8(b, i + 4), u8(b, i + 5), u8(b, i + 6))
                c.set(Calendar.MILLISECOND, 0)
                time = c.timeInMillis
            }
            i += 7
        }
        var pulse: Float? = null
        if (flags and 0x04 != 0 && b.size >= i + 2) { pulse = sfloat(b, i); i += 2 }
        if (flags and 0x08 != 0) i += 1 // id de usuario
        var status = 0
        if (flags and 0x10 != 0 && b.size >= i + 2) status = u8(b, i) or (u8(b, i + 1) shl 8)

        if (kPa) { sys *= 7.50062f; dia *= 7.50062f; map *= 7.50062f }
        if (sys.isNaN() || dia.isNaN() || sys < 40 || sys > 300 || dia < 20 || dia > 250) return null

        return BpReading(
            time = time,
            sys = Math.round(sys),
            dia = Math.round(dia),
            map = if (map.isNaN() || map <= 0) null else Math.round(map),
            pulse = pulse?.takeIf { !it.isNaN() && it in 25f..250f }?.let { Math.round(it) },
            movement = status and 0x01 != 0,
            cuffLoose = status and 0x02 != 0,
            irregular = status and 0x04 != 0,
        )
    }

    /** Presión actual del brazalete (mmHg) mientras infla/desinfla. */
    fun parseCuff(b: ByteArray): Int? {
        if (b.size < 3) return null
        var v = sfloat(b, 1)
        if (u8(b, 0) and 0x01 != 0) v *= 7.50062f
        return if (v.isNaN() || v < 0 || v > 320) null else Math.round(v)
    }

    /** Clasificación orientativa (AHA) de la presión arterial. */
    fun category(sys: Int, dia: Int): Pair<String, String> = when {
        sys >= 180 || dia >= 120 -> "Crisis hipertensiva" to "#D50000"
        sys >= 140 || dia >= 90 -> "Hipertensión grado 2" to "#FF5252"
        sys >= 130 || dia >= 80 -> "Hipertensión grado 1" to "#FF9100"
        sys >= 120 -> "Elevada" to "#FFD740"
        sys < 90 || dia < 60 -> "Baja" to "#4FC3F7"
        else -> "Normal" to "#00E676"
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    /** SFLOAT IEEE-11073: mantisa de 12 bits con signo + exponente de 4 bits con signo. */
    private fun sfloat(b: ByteArray, i: Int): Float {
        val raw = u8(b, i) or (u8(b, i + 1) shl 8)
        if (raw == 0x07FF || raw == 0x0800 || raw == 0x07FE || raw == 0x0802 || raw == 0x0801) return Float.NaN
        var mantissa = raw and 0x0FFF
        if (mantissa >= 0x0800) mantissa -= 0x1000
        var exponent = raw shr 12
        if (exponent >= 0x08) exponent -= 0x10
        return (mantissa * Math.pow(10.0, exponent.toDouble())).toFloat()
    }
}
