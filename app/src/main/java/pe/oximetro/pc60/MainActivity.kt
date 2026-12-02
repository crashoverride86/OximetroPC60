package pe.oximetro.pc60

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity(), BleOximeter.Listener {

    private lateinit var ble: BleOximeter
    private lateinit var parser: Pc60Parser

    private lateinit var txtStatus: TextView
    private lateinit var txtSpo2: TextView
    private lateinit var txtPr: TextView
    private lateinit var txtPi: TextView
    private lateinit var txtStats: TextView
    private lateinit var txtRaw: TextView
    private lateinit var scrollRaw: ScrollView
    private lateinit var wave: WaveView
    private lateinit var btnDisconnect: Button

    private val devices = ArrayList<BluetoothDevice>()
    private val deviceLabels = ArrayList<String>()
    private lateinit var listAdapter: ArrayAdapter<String>

    // Registro de mediciones (1 por segundo como máximo)
    private data class Reading(val time: Long, val spo2: Int, val pr: Int, val pi: Float?)
    private val readings = ArrayList<Reading>()
    private var lastSaved = 0L
    private val rawLines = LinkedList<String>()
    private var totalBytes = 0L
    private var rawCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        txtSpo2 = findViewById(R.id.txtSpo2)
        txtPr = findViewById(R.id.txtPr)
        txtPi = findViewById(R.id.txtPi)
        txtStats = findViewById(R.id.txtStats)
        txtRaw = findViewById(R.id.txtRaw)
        scrollRaw = findViewById(R.id.scrollRaw)
        wave = findViewById(R.id.wave)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        ble = BleOximeter(applicationContext, this)
        parser = Pc60Parser(
            onParams = { spo2, pr, pi -> showParams(spo2, pr, pi) },
            onWave = { wave.add(it) }
        )

        val list = findViewById<ListView>(R.id.listDevices)
        listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, deviceLabels)
        list.adapter = listAdapter
        list.setOnItemClickListener { _, _, pos, _ ->
            if (hasPermissions()) {
                rawLines.clear(); totalBytes = 0; rawCount = 0
                scrollRaw.visibility = View.VISIBLE
                ble.connect(devices[pos])
            }
        }

        findViewById<Button>(R.id.btnScan).setOnClickListener { startScanFlow() }
        btnDisconnect.setOnClickListener { ble.disconnect(); onStatus("Desconectado", false) }
        findViewById<Button>(R.id.btnShare).setOnClickListener { shareCsv() }
        findViewById<Button>(R.id.btnRaw).setOnClickListener {
            scrollRaw.visibility = if (scrollRaw.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshRaw()
        }
        findViewById<Button>(R.id.btnShareLog).setOnClickListener { shareLog() }
    }

    // ---------------- Permisos ----------------

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions(): Boolean = requiredPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScanFlow() {
        if (!hasPermissions()) {
            requestPermissions(requiredPermissions(), REQ_PERMS); return
        }
        if (!ble.isBluetoothOn) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT)
            return
        }
        devices.clear(); deviceLabels.clear(); listAdapter.notifyDataSetChanged()
        ble.startScan()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == REQ_PERMS) {
            if (hasPermissions()) startScanFlow()
            else onStatus("Sin permisos de Bluetooth no se puede buscar el equipo", false)
        }
    }

    @Deprecated("API clásica, suficiente aquí")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BT && ble.isBluetoothOn) startScanFlow()
    }

    // ---------------- Callbacks BLE ----------------

    override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) {
        val idx = devices.indexOfFirst { it.address == device.address }
        val likely = LIKELY_NAMES.any { name.uppercase().contains(it) }
        val label = (if (likely) "★ " else "") + "$name  (${device.address})  ${rssi}dBm"
        if (idx >= 0) {
            deviceLabels[idx] = label
        } else if (likely) {
            devices.add(0, device); deviceLabels.add(0, label)
        } else {
            devices.add(device); deviceLabels.add(label)
        }
        listAdapter.notifyDataSetChanged()
    }

    override fun onStatus(text: String, connected: Boolean) {
        txtStatus.text = text
        txtStatus.setTextColor(if (connected) Color.parseColor("#2E7D32") else Color.parseColor("#455A64"))
        btnDisconnect.isEnabled = connected
        if (connected) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            showParams(null, null, null); wave.clear()
        }
    }

    override fun onBytes(data: ByteArray) {
        // Registro crudo (útil si otro modelo usa un formato distinto)
        totalBytes += data.size
        if (rawCount < 40) { // solo los primeros paquetes, para no llenar la pantalla
            rawCount++
            addLine("DATOS: " + data.joinToString(" ") { "%02X".format(it) })
        }
        parser.feed(data)
    }

    override fun onLog(text: String) = addLine(text)

    private fun addLine(t: String) {
        rawLines.addLast(t)
        while (rawLines.size > 200) rawLines.removeFirst()
        refreshRaw()
    }

    private fun refreshRaw() {
        if (scrollRaw.visibility != View.VISIBLE) return
        txtRaw.text = "Bytes recibidos: $totalBytes\n" + rawLines.joinToString("\n")
        scrollRaw.post { scrollRaw.fullScroll(View.FOCUS_DOWN) }
    }

    private fun shareLog() {
        val text = "Diagnóstico Oxímetro PC-60NW (Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL})\n" +
                "Bytes recibidos: $totalBytes\n" + rawLines.joinToString("\n")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, "Compartir diagnóstico"))
    }

    // ---------------- Mostrar y guardar ----------------

    private fun showParams(spo2: Int?, pr: Int?, pi: Float?) {
        txtSpo2.text = spo2?.toString() ?: "--"
        txtPr.text = pr?.toString() ?: "--"
        txtPi.text = pi?.let { String.format(Locale.US, "%.1f", it) } ?: "--"
        txtSpo2.setTextColor(
            when {
                spo2 == null -> Color.WHITE
                spo2 < 90 -> Color.parseColor("#FF5252")
                spo2 < 94 -> Color.parseColor("#FFD740")
                else -> Color.WHITE
            }
        )

        if (spo2 != null && pr != null) {
            val now = System.currentTimeMillis()
            if (now - lastSaved >= 1000) {
                lastSaved = now
                readings.add(Reading(now, spo2, pr, pi))
                val s = readings.map { it.spo2 }
                txtStats.text = "Registros: ${readings.size}   SpO2 mín ${s.min()} / máx ${s.max()}" +
                        "   Pulso prom ${readings.map { it.pr }.average().toInt()}"
            }
        }
    }

    private fun shareCsv() {
        if (readings.isEmpty()) {
            Toast.makeText(this, "Aún no hay mediciones", Toast.LENGTH_SHORT).show(); return
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val csv = buildString {
            append("fecha_hora,spo2,pulso,pi\n")
            for (r in readings) {
                append(fmt.format(Date(r.time))).append(',')
                    .append(r.spo2).append(',').append(r.pr).append(',')
                    .append(r.pi?.let { String.format(Locale.US, "%.1f", it) } ?: "").append('\n')
            }
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Mediciones oxímetro PC-60NW")
            putExtra(Intent.EXTRA_TEXT, csv)
        }
        startActivity(Intent.createChooser(send, "Compartir mediciones"))
    }

    override fun onDestroy() {
        ble.stopScan()
        ble.disconnect()
        super.onDestroy()
    }

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_BT = 2
        private val LIKELY_NAMES = listOf("PC-60", "PC60", "POD", "OXI", "SPO2", "HEAL", "CREATIVE")
    }
}
