package pe.oximetro.pc60

/**
 * Decodificador del protocolo Bluetooth de los oxímetros Creative / Heal Force
 * (PC-60NW, POD-1W, PC-60FW y similares).
 *
 * Cada paquete tiene la forma:
 *   AA 55 | token | largo | tipo | datos... | crc
 * donde "largo" = cantidad de bytes que siguen (tipo + datos + crc).
 *
 *  tipo 0x01 -> parámetros:  [SpO2] [PR bajo] [PR alto] [PI x10] ...
 *  tipo 0x02 -> onda pletismográfica: 5 muestras (0..127)
 *
 * Los paquetes pueden llegar partidos en varias notificaciones BLE,
 * por eso se acumulan en un buffer.
 */
class Pc60Parser(
    private val onParams: (spo2: Int?, pr: Int?, pi: Float?) -> Unit,
    private val onWave: (samples: IntArray) -> Unit,
) {
    private val buf = ArrayList<Int>(256)

    fun feed(data: ByteArray) {
        for (b in data) buf.add(b.toInt() and 0xFF)
        if (buf.size > 1024) buf.clear() // protección ante basura

        while (true) {
            // 1) Buscar cabecera AA 55
            var start = -1
            for (i in 0 until buf.size - 1) {
                if (buf[i] == 0xAA && buf[i + 1] == 0x55) { start = i; break }
            }
            if (start < 0) {
                // Conservar un posible 0xAA final
                val keepLast = buf.isNotEmpty() && buf.last() == 0xAA
                buf.clear()
                if (keepLast) buf.add(0xAA)
                return
            }
            if (start > 0) repeat(start) { buf.removeAt(0) }

            if (buf.size < 4) return
            val len = buf[3]
            if (len < 2 || len > 64) { buf.removeAt(0); continue }
            val total = 4 + len
            if (buf.size < total) return

            val pkt = IntArray(total) { buf[it] }
            repeat(total) { buf.removeAt(0) }
            if (crcMaxim(pkt, total - 1) == pkt[total - 1]) handle(pkt)
        }
    }

    /** CRC-8 Maxim (reflejado, 0x8C) sobre todo el paquete menos el último byte. */
    private fun crcMaxim(p: IntArray, n: Int): Int {
        var crc = 0
        for (i in 0 until n) {
            crc = crc xor p[i]
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 }
        }
        return crc
    }

    private fun handle(p: IntArray) {
        val type = p[4]
        when (type) {
            0x01 -> if (p.size >= 10) {
                val spo2Raw = p[5]
                val prRaw = p[6] or (p[7] shl 8)
                val piRaw = p[8]
                val spo2 = spo2Raw.takeIf { it in 35..100 }
                val pr = prRaw.takeIf { it in 25..300 }
                val pi = if (piRaw in 1..250) piRaw / 10f else null
                onParams(spo2, pr, pi)
            }
            0x02 -> {
                // muestras entre el byte de tipo y el CRC final
                val n = p.size - 6
                if (n > 0) onWave(IntArray(n) { p[5 + it] and 0x7F })
            }
        }
    }
}
