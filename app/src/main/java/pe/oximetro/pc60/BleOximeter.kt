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
        bytesReceived = 0
        log("Conectando a ${device.name} ${device.address}")
        listener.onStatus("Conectando a ${device.name ?: device.address}…", false)
        gatt = if (Build.VERSION.SDK_INT >= 23)
            device.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        else device.connectGatt(ctx, false, gattCb)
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

    private val gattCb = object : BluetoothGattCallback() {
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
                main.post { listener.onStatus("Desconectado (estado $status)", false) }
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
            // Primero las características típicas de oxímetros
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
        ) = deliver(value)

        // Android 12 o anterior
        @Deprecated("Usado solo en Android < 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            deliver(ch.value ?: return)
        }
    }

    private fun deliver(value: ByteArray) {
        bytesReceived += value.size
        val copy = value.copyOf()
        main.post { listener.onBytes(copy) }
    }

    private fun writeNextDescriptor(g: BluetoothGatt) {
        if (gatt != g) return
        val d = pendingDescriptors.peek() ?: run { startReads(g); return }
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
        val c = pendingReads.poll() ?: return
        if (!g.readCharacteristic(c)) main.postDelayed({ readNext(g) }, 200)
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
            "6e400003", // Nordic UART TX (PC-60FW / PC-60NW)
            "0000ffe4", "0000ffe1", "0000fff1", "0000fff4", "0000cdeb",
            "49535343-1e4d", // ISSC / Microchip
        )
    }
}
