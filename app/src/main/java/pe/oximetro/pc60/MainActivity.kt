package pe.oximetro.pc60

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

/**
 * Monitor de funciones vitales: se conecta solo y a la vez al oxímetro (SpO2, FC, onda)
 * y al tensiómetro (PA). Ambos se reconectan automáticamente.
 */
class MainActivity : Activity() {

    private lateinit var oxi: BleOximeter
    private lateinit var bp: BleOximeter
    private lateinit var scanner: BleScanner
    private lateinit var parser: Pc60Parser
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("asismed", MODE_PRIVATE) }

    // Vistas
    private lateinit var txtClock: TextView
    private lateinit var txtOxiStatus: TextView
    private lateinit var txtBpStatus: TextView
    private lateinit var txtSpo2: TextView
    private lateinit var txtPr: TextView
    private lateinit var txtPi: TextView
    private lateinit var txtHeart: TextView
    private lateinit var wave: WaveView
    private lateinit var trend: TrendView
    private lateinit var txtSummary: TextView
    private lateinit var txtBpValue: TextView
    private lateinit var txtMap: TextView
    private lateinit var txtBpPulse: TextView
    private lateinit var txtBpCategory: TextView
    private lateinit var txtBpTime: TextView
    private lateinit var txtCuff: TextView
    private lateinit var btnMeasureBp: Button
    private lateinit var listBp: LinearLayout
    private lateinit var panelDiag: View
    private lateinit var txtRaw: TextView
    private lateinit var txtGlu: TextView
    private lateinit var txtGluArrow: TextView
    private lateinit var txtGluTime: TextView
    private lateinit var txtGluInfo: TextView
    private lateinit var gluChart: GlucoseView

    // Datos
    private data class Reading(val time: Long, val spo2: Int, val pr: Int, val pi: Float?)
    private val readings = ArrayList<Reading>()
    private var lastSaved = 0L
    private val bpHistory = ArrayList<BpReading>()
    private var bpAwaiting = false
    private var monitoring = false

    // Diagnóstico
    private val rawLines = LinkedList<String>()
    private var oxiBytes = 0L
    private var rawCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        if (Build.VERSION.SDK_INT >= 21) window.statusBarColor = Color.parseColor("#0A5C8A")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        txtClock = findViewById(R.id.txtClock)
        txtOxiStatus = findViewById(R.id.txtOxiStatus)
        txtBpStatus = findViewById(R.id.txtBpStatus)
        txtSpo2 = findViewById(R.id.txtSpo2)
        txtPr = findViewById(R.id.txtPr)
        txtPi = findViewById(R.id.txtPi)
        txtHeart = findViewById(R.id.txtHeart)
        wave = findViewById(R.id.wave)
        trend = findViewById(R.id.trend)
        txtSummary = findViewById(R.id.txtSummary)
        txtBpValue = findViewById(R.id.txtBpValue)
        txtMap = findViewById(R.id.txtMap)
        txtBpPulse = findViewById(R.id.txtBpPulse)
        txtBpCategory = findViewById(R.id.txtBpCategory)
        txtBpTime = findViewById(R.id.txtBpTime)
        txtCuff = findViewById(R.id.txtCuff)
        btnMeasureBp = findViewById(R.id.btnMeasureBp)
        listBp = findViewById(R.id.listBp)
        panelDiag = findViewById(R.id.panelDiag)
        txtRaw = findViewById(R.id.txtRaw)
        txtGlu = findViewById(R.id.txtGlu)
        txtGluArrow = findViewById(R.id.txtGluArrow)
        txtGluTime = findViewById(R.id.txtGluTime)
        txtGluInfo = findViewById(R.id.txtGluInfo)
        gluChart = findViewById(R.id.gluChart)
        GlucoseStore.listener = { r ->
            addLine("[GLU] ${r.mgdl} mg/dL ${GlucoseStore.arrow(r.rate)} (${r.sensor ?: "CGM"})")
            renderGlucose()
        }
        renderGlucose()

        parser = Pc60Parser(
            onParams = { spo2, pr, pi -> showOxi(spo2, pr, pi) },
            onWave = { wave.add(it) }
        )
        oxi = BleOximeter(applicationContext, oxiListener)
        bp = BleOximeter(applicationContext, bpListener)
        scanner = BleScanner(applicationContext) { d, name, _ -> onDeviceFound(d, name) }

        btnMeasureBp.setOnClickListener { startBpMeasurement() }
        findViewById<Button>(R.id.btnDevices).setOnClickListener { showDevicesDialog() }
        findViewById<Button>(R.id.btnShare).setOnClickListener { shareCsv() }
        findViewById<Button>(R.id.btnReset).setOnClickListener { resetSession() }
        findViewById<Button>(R.id.btnRaw).setOnClickListener {
            panelDiag.visibility = if (panelDiag.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshRaw()
        }
        findViewById<Button>(R.id.btnShareLog).setOnClickListener { shareLog() }

        loadBpHistory()
        bpHistory.lastOrNull()?.let { showBp(it) }
        renderBpHistory()
        updateChips()
        ui.post(clock)
        ensureReadyAndStart()
    }

    // ================= Permisos y arranque =================

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = requiredPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun btOn(): Boolean =
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true

    private fun ensureReadyAndStart() {
        if (!hasPermissions()) { requestPermissions(requiredPermissions(), REQ_PERMS); return }
        if (!btOn()) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT)
            return
        }
        if (!monitoring) {
            monitoring = true
            ui.post(watchdog)
            addLine("Monitor iniciado. Buscando oxímetro y tensiómetro…")
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == REQ_PERMS) {
            if (hasPermissions()) ensureReadyAndStart()
            else toast("Sin permisos de Bluetooth el monitor no puede conectarse")
        }
    }

    @Deprecated("API clásica, suficiente aquí")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BT) ensureReadyAndStart()
    }

    /** Cada 3 s: mantiene la búsqueda encendida mientras falte algún equipo. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!monitoring) return
            if (btOn() && hasPermissions()) {
                val missing = oxi.state == BleOximeter.IDLE || bp.state == BleOximeter.IDLE
                if (missing) scanner.start() else scanner.stop()
                scanner.refreshIfOld()
            }
            updateChips()
            ui.postDelayed(this, 3_000)
        }
    }

    private val clock = object : Runnable {
        override fun run() {
            txtClock.text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            renderGlucose()
            ui.postDelayed(this, 15_000)
        }
    }

    // ================= Asignación automática de equipos =================

    private enum class Kind { OXI, BP, OTHER }

    private fun kindOf(name: String): Kind {
        val n = name.uppercase()
        return when {
            BP_NAMES.any { n.contains(it) } -> Kind.BP
            OXI_NAMES.any { n.contains(it) } -> Kind.OXI
            else -> Kind.OTHER
        }
    }

    private fun onDeviceFound(d: BluetoothDevice, name: String) {
        val oxiMac = prefs.getString("oxi_mac", null)
        val bpMac = prefs.getString("bp_mac", null)
        val kind = kindOf(name)
        val isOxi = d.address == oxiMac || (oxiMac == null && kind == Kind.OXI)
        val isBp = d.address == bpMac || (bpMac == null && kind == Kind.BP)

        if (isOxi && oxi.state == BleOximeter.IDLE && d.address != bp.address) {
            prefs.edit().putString("oxi_mac", d.address).putString("oxi_name", name).apply()
            oxiBytes = 0; rawCount = 0
            oxi.connect(d)
        } else if (isBp && bp.state == BleOximeter.IDLE && d.address != oxi.address) {
            prefs.edit().putString("bp_mac", d.address).putString("bp_name", name).apply()
            bp.connect(d)
        }
        updateChips()
    }

    private fun updateChips() {
        val oxiName = prefs.getString("oxi_name", null) ?: "Oxímetro"
        val bpName = prefs.getString("bp_name", null)?.removePrefix("Yuwell ") ?: "Tensiómetro"
        txtOxiStatus.text = when (oxi.state) {
            BleOximeter.CONNECTED -> "● $oxiName"
            BleOximeter.CONNECTING -> "◌ $oxiName conectando…"
            else -> "○ Oxímetro: pon el dedo"
        }
        txtOxiStatus.setTextColor(if (oxi.state == BleOximeter.CONNECTED) Color.parseColor("#A7FFEB") else Color.WHITE)
        txtBpStatus.text = when (bp.state) {
            BleOximeter.CONNECTED -> "● $bpName"
            BleOximeter.CONNECTING -> "◌ $bpName conectando…"
            else -> if (prefs.getString("bp_mac", null) != null) "○ $bpName en espera" else "○ Tensiómetro: buscando"
        }
        txtBpStatus.setTextColor(if (bp.state == BleOximeter.CONNECTED) Color.parseColor("#A7FFEB") else Color.WHITE)
    }

    private fun showDevicesDialog() {
        val msg = "Oxímetro: ${prefs.getString("oxi_name", "—")} (${prefs.getString("oxi_mac", "sin vincular")})\n" +
                "Tensiómetro: ${prefs.getString("bp_name", "—")} (${prefs.getString("bp_mac", "sin vincular")})\n\n" +
                "La app se conecta sola a estos equipos. Si cambias de equipo, toca \"Olvidar equipos\" " +
                "y enciende los nuevos para que se vinculen automáticamente.\n\n" +
                "GLUCOSA (Yuwell Anytime 5):\n" +
                "1. Instala JugglucoNG y conecta allí tu sensor Anytime 5.\n" +
                "2. En JugglucoNG: Settings → Sharing → Apps on this phone → Glucodata broadcast → marca \"ASISMED Oxímetro\".\n" +
                "3. La glucosa aparecerá sola en este monitor.\n" +
                "Nota: el sensor solo se conecta a una app a la vez (JugglucoNG o la app oficial)."
        AlertDialog.Builder(this)
            .setTitle("Equipos vinculados")
            .setMessage(msg)
            .setPositiveButton("Cerrar", null)
            .setNegativeButton("Olvidar equipos") { _, _ ->
                prefs.edit().remove("oxi_mac").remove("oxi_name").remove("bp_mac").remove("bp_name").apply()
                oxi.disconnectByUser(); bp.disconnectByUser()
                clearOxi(); updateChips()
                toast("Equipos olvidados. Enciende los equipos para vincularlos de nuevo.")
            }
            .show()
    }

    // ================= Oxímetro =================

    private val oxiListener = object : BleOximeter.Listener {
        override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) {}
        override fun onStatus(text: String, connected: Boolean) {
            if (!connected && oxi.state == BleOximeter.IDLE) clearOxi()
            updateChips()
        }
        override fun onBytes(data: ByteArray) {
            oxiBytes += data.size
            if (rawCount < 20) {
                rawCount++
                addLine("[SpO2] DATOS: " + data.joinToString(" ") { "%02X".format(it) })
            }
            parser.feed(data)
        }
        override fun onLog(text: String) = addLine("[SpO2] $text")
    }

    private fun showOxi(spo2: Int?, pr: Int?, pi: Float?) {
        txtSpo2.text = spo2?.toString() ?: "--"
        txtPr.text = pr?.toString() ?: "--"
        txtPi.text = "PI " + (pi?.let { String.format(Locale.US, "%.1f", it) } ?: "--")
        txtSpo2.setTextColor(
            when {
                spo2 == null -> Color.parseColor("#4FC3F7")
                spo2 < 90 -> Color.parseColor("#FF5252")
                spo2 < 94 -> Color.parseColor("#FFD740")
                else -> Color.parseColor("#4FC3F7")
            }
        )
        if (pr != null) {
            // latido visual
            txtHeart.setTextColor(Color.parseColor("#00E676"))
            ui.postDelayed({ txtHeart.setTextColor(Color.parseColor("#3300E676")) }, 200)
        }
        if (spo2 != null && pr != null) {
            val now = System.currentTimeMillis()
            if (now - lastSaved >= 1000) {
                lastSaved = now
                readings.add(Reading(now, spo2, pr, pi))
                trend.add(spo2, pr)
                updateSummary()
            }
        }
    }

    private fun clearOxi() {
        txtSpo2.text = "--"; txtPr.text = "--"; txtPi.text = "PI --"
        txtSpo2.setTextColor(Color.parseColor("#4FC3F7"))
        wave.clear()
    }

    private fun updateSummary() {
        if (readings.isEmpty()) {
            txtSummary.text = "SpO2 mín -- · máx --   ·   FC prom --   ·   00:00"; return
        }
        val secs = (readings.last().time - readings.first().time) / 1000
        txtSummary.text = String.format(
            Locale.US, "SpO2 mín %d · máx %d   ·   FC prom %d   ·   %02d:%02d",
            readings.minOf { it.spo2 }, readings.maxOf { it.spo2 },
            readings.map { it.pr }.average().toInt(), secs / 60, secs % 60
        )
    }

    // ================= Glucosa (CGM) =================

    private fun renderGlucose() {
        val all = GlucoseStore.all(this)
        gluChart.setData(all)
        val last = all.lastOrNull()
        if (last == null) {
            txtGlu.text = "--"; txtGluArrow.text = ""
            txtGluTime.text = "CGM sin conectar"
            txtGluInfo.visibility = View.VISIBLE
            return
        }
        val ageMin = (System.currentTimeMillis() - last.time) / 60_000
        val stale = ageMin > 15
        val color = Color.parseColor(if (stale) "#78909C" else GlucoseStore.color(last.mgdl))
        txtGlu.text = last.mgdl.toString()
        txtGlu.setTextColor(color)
        txtGluArrow.text = if (stale) "" else GlucoseStore.arrow(last.rate)
        txtGluArrow.setTextColor(color)
        txtGluTime.text = if (ageMin < 1) "ahora" else "hace $ageMin min"
        txtGluInfo.visibility = if (stale) View.VISIBLE else View.GONE
        if (stale) txtGluInfo.text = "Sin lecturas recientes del sensor. Revisa que JugglucoNG esté conectado al Anytime 5."
        else if (last.mgdl < 70) { txtGluInfo.visibility = View.VISIBLE; txtGluInfo.text = "⚠ Glucosa baja" }
        else if (last.mgdl > 250) { txtGluInfo.visibility = View.VISIBLE; txtGluInfo.text = "⚠ Glucosa alta" }
    }

    // ================= Tensiómetro =================

    private val bpListener = object : BleOximeter.Listener {
        override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) {}
        override fun onStatus(text: String, connected: Boolean) {
            if (!connected) txtCuff.visibility = View.GONE
            updateChips()
        }
        override fun onBytes(data: ByteArray) {
            addLine("[PA] DATOS: " + data.joinToString(" ") { "%02X".format(it) })
        }
        override fun onLog(text: String) = addLine("[PA] $text")
        override fun onCuffPressure(mmHg: Int) {
            txtCuff.visibility = View.VISIBLE
            txtCuff.text = "Midiendo… brazalete $mmHg mmHg"
        }
        override fun onBloodPressure(r: BpReading) = handleBp(r)
    }

    /**
     * El protocolo estándar no permite inflar el brazalete desde el celular,
     * así que el botón deja el monitor listo y pide presionar START en el equipo.
     */
    private fun startBpMeasurement() {
        ensureReadyAndStart()
        bpAwaiting = true
        btnMeasureBp.isEnabled = false
        btnMeasureBp.text = "Esperando medición…"
        txtCuff.visibility = View.VISIBLE
        txtCuff.text = "Presiona START en el tensiómetro.\nEl resultado aparecerá aquí al terminar."
        scanner.start()
        ui.removeCallbacks(bpTimeout)
        ui.postDelayed(bpTimeout, 3 * 60_000)
    }

    private val bpTimeout = Runnable {
        if (bpAwaiting) {
            endBpAwaiting()
            txtCuff.visibility = View.VISIBLE
            txtCuff.text = "No llegó la medición. Revisa que el Bluetooth del tensiómetro esté activo."
        }
    }

    private fun endBpAwaiting() {
        bpAwaiting = false
        btnMeasureBp.isEnabled = true
        btnMeasureBp.text = "MEDIR PA"
        ui.removeCallbacks(bpTimeout)
    }

    private fun handleBp(r: BpReading) {
        val isNew = bpHistory.none { it.time == r.time && it.sys == r.sys && it.dia == r.dia }
        if (isNew) {
            bpHistory.add(r)
            bpHistory.sortBy { it.time }
            while (bpHistory.size > 200) bpHistory.removeAt(0)
            saveBpHistory()
        }
        val latest = bpHistory.last()
        showBp(latest)
        renderBpHistory()
        // Una medición nueva (de los últimos 10 min) completa la espera y suena un aviso
        if (isNew && System.currentTimeMillis() - r.time < 10 * 60_000) {
            if (bpAwaiting) endBpAwaiting()
            txtCuff.visibility = View.GONE
            beep()
        }
    }

    private fun showBp(r: BpReading) {
        txtBpValue.text = "${r.sys}/${r.dia}"
        txtMap.text = "PAM ${r.map ?: Math.round((r.sys + 2f * r.dia) / 3f)}"
        txtBpPulse.text = "♥ ${r.pulse ?: "--"}"
        txtBpTime.text = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(r.time))
        val (cat, color) = BloodPressure.category(r.sys, r.dia)
        val notes = buildList {
            if (r.irregular) add("pulso irregular")
            if (r.movement) add("movimiento")
            if (r.cuffLoose) add("brazalete flojo")
        }
        txtBpCategory.text = cat + if (notes.isNotEmpty()) "  ·  ⚠ " + notes.joinToString(", ") else ""
        txtBpCategory.setTextColor(Color.parseColor(color))
    }

    private fun renderBpHistory() {
        listBp.removeAllViews()
        if (bpHistory.isEmpty()) {
            listBp.addView(TextView(this).apply {
                text = "Aún no hay mediciones"
                setTextColor(Color.parseColor("#78909C"))
                setPadding(0, dp(6), 0, 0)
            })
            return
        }
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.US)
        for (r in bpHistory.takeLast(5).reversed()) {
            val (cat, color) = BloodPressure.category(r.sys, r.dia)
            listBp.addView(TextView(this).apply {
                text = "${fmt.format(Date(r.time))}   ${r.sys}/${r.dia}   ♥ ${r.pulse ?: "--"}   $cat"
                textSize = 13f
                setTextColor(Color.parseColor(color))
                setPadding(0, dp(5), 0, dp(1))
            })
        }
    }

    private fun saveBpHistory() {
        val txt = bpHistory.joinToString("\n") {
            listOf(it.time, it.sys, it.dia, it.map ?: -1, it.pulse ?: -1,
                if (it.irregular) 1 else 0, if (it.movement) 1 else 0, if (it.cuffLoose) 1 else 0
            ).joinToString(",")
        }
        prefs.edit().putString("bp", txt).apply()
    }

    private fun loadBpHistory() {
        val txt = prefs.getString("bp", "") ?: ""
        for (line in txt.split("\n")) {
            val f = line.split(",")
            if (f.size < 8) continue
            try {
                bpHistory.add(BpReading(
                    time = f[0].toLong(), sys = f[1].toInt(), dia = f[2].toInt(),
                    map = f[3].toInt().takeIf { it >= 0 }, pulse = f[4].toInt().takeIf { it >= 0 },
                    irregular = f[5] == "1", movement = f[6] == "1", cuffLoose = f[7] == "1",
                ))
            } catch (_: Exception) {}
        }
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 300)
            ui.postDelayed({ tg.release() }, 600)
        } catch (_: Exception) {}
    }

    // ================= Sesión, CSV y diagnóstico =================

    private fun resetSession() {
        readings.clear(); lastSaved = 0
        trend.clear(); updateSummary()
        toast("Nueva sesión de oximetría iniciada")
    }

    private fun shareCsv() {
        if (readings.isEmpty() && bpHistory.isEmpty() && GlucoseStore.all(this).isEmpty()) { toast("Aún no hay mediciones"); return }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val csv = buildString {
            if (readings.isNotEmpty()) {
                append("ASISMED E.I.R.L. - Registro de oximetria\n")
                append("fecha_hora,spo2,fc,pi\n")
                for (r in readings) {
                    append(fmt.format(Date(r.time))).append(',').append(r.spo2).append(',')
                        .append(r.pr).append(',')
                        .append(r.pi?.let { String.format(Locale.US, "%.1f", it) } ?: "").append('\n')
                }
                append('\n')
            }
            val glu = GlucoseStore.all(this@MainActivity)
            if (glu.isNotEmpty()) {
                append("ASISMED E.I.R.L. - Registro de glucosa (CGM)\n")
                append("fecha_hora,glucosa_mgdl,tendencia_mgdl_min\n")
                for (g in glu) append(fmt.format(Date(g.time))).append(',').append(g.mgdl).append(',')
                    .append(g.rate?.let { String.format(Locale.US, "%.1f", it) } ?: "").append('\n')
                append('\n')
            }
            if (bpHistory.isNotEmpty()) {
                append("ASISMED E.I.R.L. - Registro de presion arterial\n")
                append("fecha_hora,sistolica,diastolica,media,pulso,clasificacion,observaciones\n")
                for (r in bpHistory) {
                    val obs = listOfNotNull(
                        "pulso irregular".takeIf { r.irregular },
                        "movimiento".takeIf { r.movement },
                        "brazalete flojo".takeIf { r.cuffLoose }).joinToString(" / ")
                    append(fmt.format(Date(r.time))).append(',').append(r.sys).append(',')
                        .append(r.dia).append(',').append(r.map ?: "").append(',')
                        .append(r.pulse ?: "").append(',')
                        .append(BloodPressure.category(r.sys, r.dia).first).append(',')
                        .append(obs).append('\n')
                }
            }
        }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "ASISMED - Funciones vitales")
            putExtra(Intent.EXTRA_TEXT, csv)
        }, "Compartir mediciones"))
    }

    private fun addLine(t: String) {
        rawLines.addLast(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + t)
        while (rawLines.size > 300) rawLines.removeFirst()
        refreshRaw()
    }

    private fun refreshRaw() {
        if (panelDiag.visibility != View.VISIBLE) return
        txtRaw.text = "Bytes oxímetro: $oxiBytes\n" + rawLines.takeLast(100).joinToString("\n")
    }

    private fun shareLog() {
        val text = "Diagnóstico ASISMED (Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL})\n" +
                "Bytes oxímetro: $oxiBytes\n" + rawLines.joinToString("\n")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, "Compartir diagnóstico"))
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        monitoring = false
        GlucoseStore.listener = null
        ui.removeCallbacksAndMessages(null)
        scanner.stop()
        oxi.disconnectByUser()
        bp.disconnectByUser()
        super.onDestroy()
    }

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_BT = 2
        private val OXI_NAMES = listOf("PC-60", "PC60", "POD", "OXI", "SPO2", "HEAL", "CREATIVE")
        private val BP_NAMES = listOf("BP-", "BPM", "YUWELL", "YE6", "YE8", "BLOOD", "PRESS")
    }
}
