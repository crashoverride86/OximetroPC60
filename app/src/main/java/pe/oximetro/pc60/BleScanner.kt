package pe.oximetro.pc60

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * Búsqueda BLE continua. MainActivity la mantiene encendida mientras falte
 * algún equipo por conectar (el tensiómetro solo aparece después de medir).
 */
@SuppressLint("MissingPermission")
class BleScanner(
    ctx: Context,
    private val onFound: (device: BluetoothDevice, name: String, rssi: Int) -> Unit,
) {
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val main = Handler(Looper.getMainLooper())
    var scanning = false
        private set
    private var startedAt = 0L

    private val cb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            main.post { onFound(result.device, name, result.rssi) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post { scanning = false }
        }
    }

    fun start() {
        if (scanning || adapter?.isEnabled != true) return
        val scanner = adapter.bluetoothLeScanner ?: return
        try {
            scanner.startScan(
                null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                cb
            )
            scanning = true
            startedAt = System.currentTimeMillis()
        } catch (_: Exception) {}
    }

    fun stop() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(cb) } catch (_: Exception) {}
    }

    /** Android degrada las búsquedas muy largas: se reinicia cada 5 minutos. */
    fun refreshIfOld() {
        if (scanning && System.currentTimeMillis() - startedAt > 5 * 60_000) {
            stop()
            main.postDelayed({ start() }, 500)
        }
    }
}
