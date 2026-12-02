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
import android.os.Handler
import android.os.Looper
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
    private lateinit var txtMin: TextView
    private lateinit var txtMax: TextView
    private lateinit var txtAvgPr: TextView
    private lateinit var txtTime: TextView
    private lateinit var txtRaw: TextView
    private lateinit var panelDiag: View
    private lateinit var cardDevices: View
    private lateinit var listDevices: LinearLayout
    private lateinit var wave: WaveView
    private lateinit var trend: TrendView
    private lateinit var btnDisconnect: Button

    private val devices = ArrayList<Pair<BluetoothDevice, String>>()
    private val ui = Handler(Looper.getMainLooper())

    // Registro de mediciones (1 por segundo como máximo)
    private data class Reading(val time: Long, val spo2: Int, val pr: Int, val pi: Float?)
    private val readings = ArrayList<Reading>()
    private var lastSaved = 0L
    private var lastParamsAt = 0L
    private val rawLines = LinkedList<String>()
    private var totalBytes = 0L
    private var rawCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        if (Build.VERSION.SDK_INT >= 21) window.statusBarColor = Color.parseColor("#0A5C8A")

        txtStatus = findViewById(R.id.txtStatus)
        txtSpo2 = findViewById(R.id.txtSpo2)
        txtPr = findViewById(R.id.txtPr)
        txtPi = findViewById(R.id.txtPi)
        txtMin = findViewById(R.id.txtMin)
        txtMax = findViewById(R.id.txtMax)
        txtAvgPr = findViewById(R.id.txtAvgPr)
        txtTime = findViewById(R.id.txtTime)
        txtRaw = findViewById(R.id.txtRaw)
        panelDiag = findViewById(R.id.panelDiag)
        cardDevices = findViewById(R.id.cardDevices)
        listDevices = findViewById(R.id.listDevices)
        wave = findViewById(R.id.wave)
        trend = findViewById(R.id.trend)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        ble = BleOximeter(applicationContext, this)
        parser = Pc60Parser(
            onParams = { spo2, pr, pi -> showParams(spo2, pr, pi) },
            onWave = { wave.add(it) }
        )

        findViewById<Button>(R.id.btnScan).setOnClickListener { startScanFlow() }
        btnDisconnect.setOnClickListener { ble.disconnect(); onStatus("Desconectado", false) }
        findViewById<Button>(R.id.btnShare).setOnClickListener { shareCsv() }
        findViewById<Button>(R.id.btnReset).setOnClickListener { resetSession() }
        findViewById<Button>(R.id.btnRaw).setOnClickListener {
            panelDiag.visibility = if (panelDiag.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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
        devices.clear()
        renderDevices()
        cardDevices.visibility = View.VISIBLE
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

    // ---------------- Lista de equipos ----------------

    override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) {
        val idx = devices.indexOfFirst { it.first.address == device.address }
        val likely = LIKELY_NAMES.any { name.uppercase().contains(it) }
        val label = (if (likely) "★  " else "") + name
        when {
            idx >= 0 -> devices[idx] = device to label
            likely -> devices.add(0, device to label)
            else -> devices.add(device to label)
        }
        renderDevices()
    }

    private fun renderDevices() {
        listDevices.removeAllViews()
        if (devices.isEmpty()) {
            listDevices.addView(TextView(this).apply {
                text = "Buscando… pon el dedo en el oxímetro para encenderlo"
                setTextColor(Color.parseColor("#607D8B"))
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
            return
        }
        for ((device, label) in devices) {
            val row = TextView(this).apply {
                text = "$label\n${device.address}"
                textSize = 15f
                setTextColor(Color.parseColor("#1C2B36"))
                setBackgroundResource(R.drawable.bg_fila)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener {
                    if (hasPermissions()) {
                        rawLines.clear(); totalBytes = 0; rawCount = 0
                        ble.connect(device)
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            listDevices.addView(row, lp)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------------- Callbacks BLE ----------------

    override fun onStatus(text: String, connected: Boolean) {
        txtStatus.text = "● $text"
        txtStatus.setTextColor(if (connected) Color.parseColor("#A7FFEB") else Color.WHITE)
        btnDisconnect.isEnabled = connected
        if (connected) {
            cardDevices.visibility = View.GONE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            showParams(null, null, null)
            wave.clear()
        }
    }

    override fun onBytes(data: ByteArray) {
        if (totalBytes == 0L) onStatus("Conectado · recibiendo datos", true)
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
        if (panelDiag.visibility != View.VISIBLE) return
        txtRaw.text = "Bytes recibidos: $totalBytes\n" + rawLines.takeLast(80).joinToString("\n")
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
            lastParamsAt = now
            if (now - lastSaved >= 1000) {
                lastSaved = now
                readings.add(Reading(now, spo2, pr, pi))
                trend.add(spo2, pr)
                updateSummary()
            }
        }
    }

    private fun updateSummary() {
        if (readings.isEmpty()) {
            txtMin.text = "--"; txtMax.text = "--"; txtAvgPr.text = "--"; txtTime.text = "00:00"
            return
        }
        txtMin.text = readings.minOf { it.spo2 }.toString()
        txtMax.text = readings.maxOf { it.spo2 }.toString()
        txtAvgPr.text = readings.map { it.pr }.average().toInt().toString()
        val secs = (readings.last().time - readings.first().time) / 1000
        txtTime.text = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
    }

    private fun resetSession() {
        readings.clear()
        lastSaved = 0
        trend.clear()
        updateSummary()
        Toast.makeText(this, "Nueva medición iniciada", Toast.LENGTH_SHORT).show()
    }

    private fun shareCsv() {
        if (readings.isEmpty()) {
            Toast.makeText(this, "Aún no hay mediciones", Toast.LENGTH_SHORT).show(); return
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val csv = buildString {
            append("ASISMED E.I.R.L. - Registro de oximetria PC-60NW\n")
            append("fecha_hora,spo2,pulso,pi\n")
            for (r in readings) {
                append(fmt.format(Date(r.time))).append(',')
                    .append(r.spo2).append(',').append(r.pr).append(',')
                    .append(r.pi?.let { String.format(Locale.US, "%.1f", it) } ?: "").append('\n')
            }
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "ASISMED - Mediciones de oximetría")
            putExtra(Intent.EXTRA_TEXT, csv)
        }
        startActivity(Intent.createChooser(send, "Compartir mediciones"))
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

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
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
