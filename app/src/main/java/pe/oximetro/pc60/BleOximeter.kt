package pe.oximetro.pc60

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.LinkedList
import java.util.UUID

/**
 * Maneja la búsqueda, conexión y recepción de datos BLE.
 * Se suscribe a TODAS las características con "notify"/"indicate" del equipo
 * (primero las conocidas de oxímetros), reintenta si el teléfono está ocupado
 * y escribe un diagnóstico de todo lo que pasa.
 */
@SuppressLint("MissingPermission") // los permisos se piden en MainActivity
class BleOximeter(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int)
        fun onStatus(text: String, connected: Boolean)
        fun onBytes(data: ByteArray)
        fun onLog(text: String)
        /** Se encontró un tensiómetro (servicio estándar 0x1810). */
        fun onBpDevice() {}
        fun onBloodPressure(r: BpReading) {}
        fun onCuffPressure(mmHg: Int) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private val pendingDescriptors = LinkedList<BluetoothGattDescriptor>()
    private val pendingReads = LinkedList<BluetoothGattCharacteristic>()
    private var retries = 0
    private var bytesReceived = 0L
    private var isBp = false
    private var lastDevice: BluetoothDevice? = null
    private var userDisconnected = false
    @Volatile private var lastDataAt = 0L

    val isBluetoothOn: Boolean get() = adapter?.isEnabled == true

    private fun log(t: String) = main.post { listener.onLog(t) }

    // ---------------- BÚSQUEDA ----------------

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            main.post { listener.onDeviceFound(result.device, name, result.rssi) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post { listener.onStatus("Error al buscar (código $errorCode)", false) }
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            listener.onStatus("Bluetooth no disponible", false); return
        }
        if (scanning) return
        scanning = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCb)
        listener.onStatus("Buscando… pon el dedo en el oxímetro para encenderlo", false)
        main.postDelayed({ stopScan() }, 15_000)
    }

    fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    // ---------------- CONEXIÓN ----------------

    fun connect(device: BluetoothDevice) {
        stopScan()
        disconnect()
        userDisconnected = false
        lastDevice = device
        isBp = false
        bytesReceived = 0
        log("Conectando a ${device.name} ${device.address}")
        listener.onStatus("Conectando a ${device.name ?: device.address}…", false)
        gatt = if (Build.VERSION.SDK_INT >= 23)
            device.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        else device.connectGatt(ctx, false, gattCb)
    }

    /** Desconexión pedida por el usuario: no reconectar solo. */
    fun disconnectByUser() {
        userDisconnected = true
        disconnect()
    }

    fun disconnect() {
        gatt?.let {
            try { it.disconnect() } catch (_: Exception) {}
            try { it.close() } catch (_: Exception) {}
        }
        gatt = null
        pendingDescriptors.clear()
        pendingReads.clear()
    }

    /** Espera (autoConnect) a que el tensiómetro vuelva a aparecer tras una medición. */
    private fun reconnectBp(dev: BluetoothDevice) {
        if (userDisconnected || gatt != null) return
        log("Esperando al tensiómetro para reconectar…")
        gatt = if (Build.VERSION.SDK_INT >= 23)
            dev.connectGatt(ctx, true, gattCb, BluetoothDevice.TRANSPORT_LE)
        else dev.connectGatt(ctx, true, gattCb)
    }

    private val gattCb: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("Estado conexión: newState=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post { listener.onStatus("Conectado. Leyendo servicios…", true) }
                main.postDelayed({
                    if (Build.VERSION.SDK_INT >= 21)
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    val ok = g.discoverServices()
                    log("discoverServices() -> $ok")
                }, 800)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                if (gatt == g) gatt = null
                val dev = lastDevice
                if (isBp && !userDisconnected && dev != null) {
                    // Los tensiómetros se desconectan tras enviar la medición.
                    // Quedamos esperando a que vuelva a aparecer (próxima medición).
                    main.post { listener.onStatus("Tensiómetro en espera · mide y se conectará solo", false) }
                    main.postDelayed({ reconnectBp(dev) }, 1_000)
                } else {
                    main.post { listener.onStatus("Desconectado (estado $status)", false) }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            log("Servicios descubiertos, status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                main.post { listener.onStatus("No se pudieron leer los servicios", false) }
                return
            }
            pendingDescriptors.clear()
            pendingReads.clear()
            val known = ArrayList<BluetoothGattDescriptor>()
            val others = ArrayList<BluetoothGattDescriptor>()

            for (service in g.services) {
                log("SERVICIO ${short(service.uuid)}")
                for (ch in service.characteristics) {
                    val p = ch.properties
                    log("  CAR ${short(ch.uuid)}  [${props(p)}]")
                    val notify = p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                    val indicate = p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                    if (!notify && !indicate) continue
                    val okLocal = g.setCharacteristicNotification(ch, true)
                    val cccd = ch.getDescriptor(CCCD)
                    if (cccd == null) {
                        log("    (sin descriptor 2902; notificación local=$okLocal)")
                        continue
                    }
                    @Suppress("DEPRECATION")
                    cccd.value = if (notify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    val u = ch.uuid.toString().lowercase()
                    if (KNOWN_DATA_CHARS.any { u.startsWith(it) }) known.add(cccd) else others.add(cccd)
                }
            }
            if (g.services.any { it.uuid.toString().lowercase().startsWith(BloodPressure.SERVICE) }) {
                isBp = true
                log("Tensiómetro detectado (servicio estándar de presión arterial)")
                main.post { listener.onBpDevice() }
            }
            // Primero las características típicas (presión y oxímetro)
            pendingDescriptors.addAll(known)
            pendingDescriptors.addAll(others)
            val count = pendingDescriptors.size
            log("Notificaciones a activar: $count")
            main.post {
                listener.onStatus(
                    if (count > 0) "Conectado ✔  Esperando datos…" else "Conectado, pero el equipo no ofrece notificaciones",
                    true
                )
            }
            retries = 0
            main.postDelayed({ writeNextDescriptor(g) }, 300)
            // Aviso si en 6 s no llega nada
            main.postDelayed({
                if (gatt == g && bytesReceived == 0L)
                    log("⚠ 6 s sin datos. ¿Tienes el dedo dentro del oxímetro?")
            }, 6_000)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            log("  activar ${short(d.characteristic.uuid)} -> ${if (status == 0) "OK" else "ERROR $status"}")
            retries = 0
            main.postDelayed({ writeNextDescriptor(g) }, 150)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            logRead(ch, value, status)
            main.postDelayed({ readNext(g) }, 100)
        }

        @Deprecated("Android < 13")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            logRead(ch, ch.value ?: ByteArray(0), status)
            main.postDelayed({ readNext(g) }, 100)
        }

        // Android 13+
        override fun onCharacteristicChanged(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray
        ) = deliver(ch, value)

        // Android 12 o anterior
        @Deprecated("Usado solo en Android < 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            deliver(ch, ch.value ?: return)
        }
    }

    private fun deliver(ch: BluetoothGattCharacteristic, value: ByteArray) {
        bytesReceived += value.size
        lastDataAt = System.currentTimeMillis()
        val copy = value.copyOf()
        val u = ch.uuid.toString().lowercase()
        when {
            u.startsWith(BloodPressure.MEASUREMENT) -> {
                log("PRESIÓN ${short(ch.uuid)}: " + copy.joinToString(" ") { "%02X".format(it) })
                val r = BloodPressure.parseMeasurement(copy)
                if (r != null) main.post { listener.onBloodPressure(r) }
                else log("  (no se pudo interpretar la medición)")
            }
            u.startsWith(BloodPressure.CUFF) -> {
                val p = BloodPressure.parseCuff(copy)
                if (p != null) main.post { listener.onCuffPressure(p) }
            }
            else -> main.post { listener.onBytes(copy) }
        }
    }

    private fun writeNextDescriptor(g: BluetoothGatt) {
        if (gatt != g) return
        val d = pendingDescriptors.peek() ?: run {
            sendStartCommands(g)
            main.postDelayed({ startReads(g) }, 1_500)
            return
        }
        @Suppress("DEPRECATION")
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, d.value) == BluetoothStatusCodes.SUCCESS
        } else {
            g.writeDescriptor(d)
        }
        if (ok) {
            pendingDescriptors.poll()
        } else if (retries < 5) {
            retries++
            log("  teléfono ocupado, reintento $retries para ${short(d.characteristic.uuid)}")
            main.postDelayed({ writeNextDescriptor(g) }, 400)
        } else {
            log("  no se pudo activar ${short(d.characteristic.uuid)}, sigo con la siguiente")
            pendingDescriptors.poll(); retries = 0
            main.postDelayed({ writeNextDescriptor(g) }, 200)
        }
    }

    /** Lee las características legibles (nombre, modelo, etc.) solo para el diagnóstico. */
    private fun startReads(g: BluetoothGatt) {
        pendingReads.clear()
        for (s in g.services) for (c in s.characteristics)
            if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) pendingReads.add(c)
        log("Activación terminada. Bytes recibidos hasta ahora: $bytesReceived")
        readNext(g)
    }

    private fun readNext(g: BluetoothGatt) {
        if (gatt != g) return
        val c = pendingReads.poll() ?: run {
            // Lecturas terminadas: si en 3 s no llega nada, probar comandos de inicio
            // (nunca en tensiómetros: no hay que mandarles comandos desconocidos)
            if (!isBp) main.postDelayed({ if (gatt == g && bytesReceived == 0L) startProbe(g) }, 3_000)
            return
        }
        if (!g.readCharacteristic(c)) main.postDelayed({ readNext(g) }, 200)
    }

    // ---------------- COMANDO DE INICIO (PC-60NW-1, módulo FFB0) ----------------
    // Descubierto con el diagnóstico: el equipo no transmite hasta recibir
    //   AA 55 0F 03 84 01 xx   (activar envío de parámetros)
    // y responde AA 55 0F 03 04 01 CF. 0x85 activa el envío de la onda.

    private fun writeRaw(g: BluetoothGatt, ch: BluetoothGattCharacteristic, data: ByteArray) {
        val type = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, data, type)
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = type
            @Suppress("DEPRECATION")
            ch.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    private fun startCommands(): List<ByteArray> {
        fun cmd(vararg body: Int): ByteArray {
            val head = intArrayOf(0xAA, 0x55, 0x0F, body.size + 1) + body
            return bytes(head + crc8(head, 0x31, true)) // CRC-8 Maxim, el que usa el equipo
        }
        return listOf(
            bytes(intArrayOf(0xAA, 0x55, 0x0F, 0x03, 0x84, 0x01, 0x57)), // probado y funcionó
            cmd(0x84, 0x01), // activar parámetros (CRC correcto)
            cmd(0x85, 0x01), // activar onda
        )
    }

    private fun sendStartCommands(g: BluetoothGatt) {
        val targets = g.services.filter { it.uuid.toString().startsWith("0000ffb0") }
            .flatMap { it.characteristics }
            .filter { it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 }
            .sortedByDescending { it.uuid.toString().startsWith("0000ffb2") } // FFB2 primero
        if (targets.isEmpty()) return // otros modelos transmiten solos
        log("Enviando comando de inicio…")
        var delay = 0L
        for (c in startCommands()) for (t in targets) {
            main.postDelayed({ if (gatt == g) writeRaw(g, t, c) }, delay)
            delay += 150
        }
        scheduleKeepAlive(g)
    }

    /** Si el equipo deja de mandar datos 4 s, se vuelve a enviar el comando de inicio. */
    private fun scheduleKeepAlive(g: BluetoothGatt) {
        main.postDelayed({
            if (gatt != g) return@postDelayed
            if (lastDataAt > 0 && System.currentTimeMillis() - lastDataAt > 4_000) {
                log("Sin datos 4 s, reenviando comando de inicio")
                lastDataAt = System.currentTimeMillis()
                sendStartCommands(g)
            } else scheduleKeepAlive(g)
        }, 2_000)
    }

    // ---------------- PRUEBA DE COMANDOS (solo si nada funcionó) ----------------

    private data class Probe(val label: String, val ch: BluetoothGattCharacteristic, val data: ByteArray)
    private val probes = LinkedList<Probe>()
    private var lastProbe: String? = null

    /** Algunos módulos no transmiten hasta recibir algo. Probamos comandos típicos uno por uno. */
    private fun startProbe(g: BluetoothGatt) {
        val writable = g.services.flatMap { it.characteristics }.filter {
            val p = it.properties
            (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0 &&
                    !it.uuid.toString().startsWith("00002a") // no tocar servicios estándar
        }
        if (writable.isEmpty()) { log("No hay canales para enviar comandos"); return }
        probes.clear()
        for (cmd in candidateCommands()) for (c in writable)
            probes.add(Probe(cmd.first, c, cmd.second))
        log("Sin datos. Probando ${probes.size} comandos de inicio…")
        main.post { listener.onStatus("Probando comandos de inicio…", true) }
        nextProbe(g)
    }

    private fun nextProbe(g: BluetoothGatt) {
        if (gatt != g) return
        if (bytesReceived > 0) {
            log("✅ ¡Llegaron datos! Comando que funcionó: $lastProbe")
            main.post { listener.onStatus("Conectado ✔  Recibiendo datos", true) }
            return
        }
        val pr = probes.poll() ?: run {
            log("❌ Ningún comando activó la transmisión.")
            main.post { listener.onStatus("Conectado, pero el equipo no transmite", true) }
            return
        }
        lastProbe = "${pr.label} en ${short(pr.ch.uuid)}: ${pr.data.joinToString(" ") { "%02X".format(it) }}"
        log("→ $lastProbe")
        writeRaw(g, pr.ch, pr.data)
        main.postDelayed({ nextProbe(g) }, 1_500)
    }

    /** Comandos candidatos: bytes sueltos y comandos del protocolo AA 55 0F con dos tipos de CRC. */
    private fun candidateCommands(): List<Pair<String, ByteArray>> {
        val list = ArrayList<Pair<String, ByteArray>>()
        list.add("byte 00" to byteArrayOf(0x00))
        list.add("byte FF" to byteArrayOf(0xFF.toByte()))
        list.add("byte 01" to byteArrayOf(0x01))
        // cuerpo del protocolo: token 0F, largo, comando, parámetro
        val bodies = listOf(
            "pedir versión" to intArrayOf(0x81),
            "activar parámetros" to intArrayOf(0x84, 0x01),
            "activar onda" to intArrayOf(0x85, 0x01),
            "iniciar medición" to intArrayOf(0x82, 0x01),
            "consulta 83" to intArrayOf(0x83),
            "comando 01" to intArrayOf(0x01),
        )
        for ((name, b) in bodies) {
            val head = intArrayOf(0xAA, 0x55, 0x0F, b.size + 1) + b
            list.add("$name (crc07)" to bytes(head + crc8(head, 0x07, false)))
            list.add("$name (crcMaxim)" to bytes(head + crc8(head, 0x31, true)))
        }
        // texto plano, por si el módulo espera comandos AT
        list.add("texto START" to "START\r\n".toByteArray())
        return list
    }

    private fun bytes(a: IntArray) = ByteArray(a.size) { a[it].toByte() }

    private fun crc8(data: IntArray, poly: Int, reflected: Boolean): Int {
        var crc = 0
        if (!reflected) {
            for (d in data) {
                crc = crc xor d
                repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor poly) and 0xFF else (crc shl 1) and 0xFF }
            }
        } else {
            for (d in data) {
                crc = crc xor d
                repeat(8) { crc = if (crc and 0x01 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 }
            }
        }
        return crc and 0xFF
    }

    private fun logRead(ch: BluetoothGattCharacteristic, v: ByteArray, status: Int) {
        val hex = v.joinToString(" ") { "%02X".format(it) }
        val txt = v.map { if (it in 32..126) it.toInt().toChar() else '.' }.joinToString("")
        log("  leer ${short(ch.uuid)} st=$status: $hex  \"$txt\"")
    }

    private fun short(u: UUID): String {
        val s = u.toString()
        return if (s.endsWith("-0000-1000-8000-00805f9b34fb")) s.substring(4, 8).uppercase() else s.uppercase()
    }

    private fun props(p: Int): String = buildList {
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("leer")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("escribir")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("escribirSR")
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("notify")
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("indicate")
    }.joinToString(",")

    companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        // Prefijos de características de datos usadas por oxímetros chinos comunes
        private val KNOWN_DATA_CHARS = listOf(
            "00002a35", "00002a36", // presión arterial estándar
            "6e400003", // Nordic UART TX (PC-60FW / PC-60NW)
            "0000ffe4", "0000ffe1", "0000fff1", "0000fff4", "0000cdeb",
            "49535343-1e4d", // ISSC / Microchip
        )
    }
}
