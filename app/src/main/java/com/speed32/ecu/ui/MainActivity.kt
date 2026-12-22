package com.speed32.ecu.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.speed32.ecu.R
import com.speed32.ecu.ble.Speed32BleManager
import com.speed32.ecu.databinding.ActivityMainBinding
import com.speed32.ecu.databinding.ItemDtcCodeBinding
import com.speed32.ecu.model.BleConnState
import com.speed32.ecu.model.BleConstants
import com.speed32.ecu.model.DiagEvent
import com.speed32.ecu.model.DtcCodeItem
import com.speed32.ecu.model.SavedCsvFile
import com.speed32.ecu.model.TelemetryFrame
import com.speed32.ecu.recorder.CsvRecorderManager
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bleManager: Speed32BleManager
    private lateinit var recorder: CsvRecorderManager
    private lateinit var filesAdapter: SavedFilesAdapter

    private val uiHandler = Handler(Looper.getMainLooper())
    private var latestFrame = TelemetryFrame()
    private var dtcScanned = false
    private var dtcActiveCount = 0
    private var dtcStoredCount = 0
    private var lastExportedFile: File? = null
    private var recBlinkAnim: AlphaAnimation? = null

    private val statsTicker = object : Runnable {
        override fun run() {
            refreshRecorderStatsUI()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (allGranted) {
            proceedBleConnect()
        } else {
            Toast.makeText(
                this,
                "Izin Bluetooth/Lokasi diperlukan untuk scan BLE SPEED32-ECU.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (bleManager.isBluetoothEnabled()) {
            bleManager.connect()
        } else {
            Toast.makeText(this, "Bluetooth masih mati.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bleManager = Speed32BleManager(applicationContext)
        recorder = CsvRecorderManager(applicationContext)

        setupRecyclerView()
        setupListeners()
        observeBleFlows()

        if (recorder.hasRecoveredSession()) {
            val st = recorder.getStats()
            binding.tvRecoverNotice.visibility = View.VISIBLE
            binding.tvRecoverNotice.text = String.format(
                Locale.US,
                "Rekaman sebelumnya ditemukan di cache (%d baris, %.1f KB). Klik Export CSV untuk menyimpan atau Clear Data untuk menghapus.",
                st.rowCount,
                st.estimatedBytes / 1024.0
            )
        }

        refreshSavedFilesList()
        refreshRecorderStatsUI()
        updateDtcClearLock()
        uiHandler.post(statsTicker)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacks(statsTicker)
        if (recorder.getStats().isRecording) {
            recorder.stopRecording()
        }
        bleManager.destroy()
    }

    private fun setupRecyclerView() {
        filesAdapter = SavedFilesAdapter(
            onShareClick = { item -> shareFile(File(item.absolutePath)) },
            onDeleteClick = { item -> confirmDeleteSavedFile(item) }
        )
        binding.rvSavedFiles.layoutManager = LinearLayoutManager(this)
        binding.rvSavedFiles.adapter = filesAdapter
    }

    private fun setupListeners() {
        binding.btnConnect.setOnClickListener {
            when (bleManager.connState.value) {
                BleConnState.DISCONNECTED -> requestPermissionsAndConnect()
                else -> bleManager.disconnect()
            }
        }

        binding.btnTabRecorder.setOnClickListener { showTab(showRecorder = true) }
        binding.btnTabDtc.setOnClickListener { showTab(showRecorder = false) }

        binding.btnStartRec.setOnClickListener {
            recorder.startRecording(latestFrame.profile)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            binding.tvRecoverNotice.visibility = View.GONE
            binding.tvRecStatus.text = "Merekam 13 kolom CSV @ 10 Hz (layar dikunci tetap menyala)..."
            startRecBlink()
            refreshRecorderStatsUI()
        }

        binding.btnStopRec.setOnClickListener {
            recorder.stopRecording()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            stopRecBlink()
            val st = recorder.getStats()
            binding.tvRecStatus.text = String.format(
                Locale.US,
                "Rekaman berhenti (%d baris, %.1f KB). Klik Export CSV untuk menyimpan.",
                st.rowCount,
                st.estimatedBytes / 1024.0
            )
            refreshRecorderStatsUI()
        }

        binding.btnExportCsv.setOnClickListener {
            val res = recorder.exportCurrentSession()
            if (res.ok) {
                lastExportedFile = res.localCopy
                binding.tvRecStatus.text = "Tersimpan: ${res.publicLocation}"
                Toast.makeText(this, "CSV diekspor: ${res.fileName}", Toast.LENGTH_LONG).show()
                refreshSavedFilesList()
            } else {
                Toast.makeText(this, res.error, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnShareCsv.setOnClickListener {
            val existing = lastExportedFile
            if (existing != null && existing.exists()) {
                shareFile(existing)
            } else {
                val res = recorder.exportCurrentSession()
                if (res.ok && res.localCopy != null) {
                    lastExportedFile = res.localCopy
                    refreshSavedFilesList()
                    shareFile(res.localCopy)
                } else {
                    Toast.makeText(this, res.error.ifEmpty { "Belum ada data untuk dibagikan." }, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnClearData.setOnClickListener {
            confirmClearCurrentSession()
        }

        binding.tvClearAllHistory.setOnClickListener {
            val files = recorder.listSavedFiles()
            if (files.isEmpty()) {
                Toast.makeText(this, "Riwayat file sudah kosong.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("Hapus Semua Riwayat CSV?")
                .setMessage("Hapus ${files.size} file CSV dari daftar riwayat internal aplikasi?\n\n(File yang sudah diekspor ke folder publik Downloads/SPEED32 tetap aman).")
                .setPositiveButton("Hapus Semua") { _, _ ->
                    val n = recorder.clearAllSavedFiles()
                    lastExportedFile = null
                    refreshSavedFilesList()
                    Toast.makeText(this, "$n file riwayat dihapus.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Batal", null)
                .show()
        }

        binding.btnScanDtc.setOnClickListener {
            if (bleManager.connState.value != BleConnState.CONNECTED) {
                Toast.makeText(this, "Hubungkan BLE SPEED32-ECU terlebih dahulu.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.tvDtcBanner.visibility = View.VISIBLE
            binding.tvDtcBanner.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            binding.tvDtcBanner.text = "Memindai Current DTC (0x74) & Stored DTC (0x73)..."
            bleManager.sendCommand(BleConstants.CMD_SCAN_DTC)
        }

        binding.btnClearDtc.setOnClickListener {
            confirmClearDtc()
        }

        binding.btnRescanEcu.setOnClickListener {
            if (bleManager.connState.value != BleConnState.CONNECTED) {
                Toast.makeText(this, "Hubungkan BLE SPEED32-ECU terlebih dahulu.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.tvDtcBanner.visibility = View.VISIBLE
            binding.tvDtcBanner.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            binding.tvDtcBanner.text = "Menjalankan ulang Two-Tier Auto-Detect ECU..."
            bleManager.sendCommand(BleConstants.CMD_RESCAN_ECU)
        }
    }

    private fun showTab(showRecorder: Boolean) {
        binding.panelRecorder.visibility = if (showRecorder) View.VISIBLE else View.GONE
        binding.panelDtc.visibility = if (showRecorder) View.GONE else View.VISIBLE
        binding.btnTabRecorder.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (showRecorder) R.color.accent_blue else R.color.bg_card)
        )
        binding.btnTabDtc.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (!showRecorder) R.color.accent_blue else R.color.bg_card)
        )
    }

    private fun observeBleFlows() {
        lifecycleScope.launch {
            bleManager.connState.collectLatest { state ->
                renderBleState(state)
            }
        }

        lifecycleScope.launch {
            bleManager.telemetry.collect { frame ->
                latestFrame = frame
                if (recorder.getStats().isRecording) {
                    recorder.appendFrame(frame)
                }
                renderTelemetry(frame)
            }
        }

        lifecycleScope.launch {
            bleManager.diagEvents.collect { event ->
                renderDiagEvent(event)
            }
        }

        lifecycleScope.launch {
            bleManager.statusMessage.collect { msg ->
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderBleState(state: BleConnState) {
        val (label, colorRes, btnText) = when (state) {
            BleConnState.DISCONNECTED -> Triple("DISCONNECTED", R.color.accent_red, "Connect")
            BleConnState.SCANNING -> Triple("SCANNING...", R.color.accent_amber, "Cancel")
            BleConnState.CONNECTING -> Triple("CONNECTING...", R.color.accent_amber, "Cancel")
            BleConnState.CONNECTED -> Triple("CONNECTED", R.color.accent_green, "Disconnect")
            BleConnState.RECONNECTING -> Triple("RECONNECTING...", R.color.accent_amber, "Cancel")
        }
        binding.tvBleStatus.text = label
        binding.tvBleStatus.setTextColor(ContextCompat.getColor(this, colorRes))
        binding.btnConnect.text = btnText
        refreshRecorderStatsUI()
        updateDtcClearLock()
    }

    private fun renderTelemetry(f: TelemetryFrame) {

        binding.tvProfileBadge.text = if (f.ecuOk) "ECU ${f.profile}" else "OFFLINE"
        binding.tvProfileBadge.setTextColor(
            ContextCompat.getColor(this, if (f.ecuOk) R.color.accent_green else R.color.text_secondary)
        )
        binding.tvEcmId.text = "ECM: ${f.ecmIdHex}"

        binding.tvGpsBadge.text = if (f.gpsValid) {
            "SAT: ${f.gpsSats} | FIX"
        } else {
            "SAT: ${f.gpsSats} | NO FIX"
        }
        binding.tvGpsBadge.setTextColor(
            ContextCompat.getColor(this, if (f.gpsValid) R.color.accent_green else R.color.accent_amber)
        )

        binding.tvSdBadge.text = if (f.sdOk) "SD: OK" else "NO SD"
        binding.tvSdBadge.setTextColor(
            ContextCompat.getColor(this, if (f.sdOk) R.color.accent_green else R.color.accent_cyan)
        )

        binding.tvGpsSpeed.text = f.gpsSpeedKmh.roundToInt().toString()
        val showVss = f.ecuOk && f.hasVss
        binding.vssDivider.visibility = if (showVss) View.VISIBLE else View.GONE
        binding.vssColumn.visibility = if (showVss) View.VISIBLE else View.GONE
        if (showVss) {
            binding.tvVssSpeed.text = f.ecuVssKmh.roundToInt().toString()
        }

        binding.tvRpm.text = f.rpm.toString()
        val dfco = f.ecuOk && f.rpm > 2000 && f.tpsPercent < 1.0f && f.injectorMs < 0.05f
        binding.tvRpmSub.text = when {
            !f.ecuOk -> "ECU Offline"
            dfco -> "DFCO Fuel Cut"
            f.rpm == 0 -> "Key ON (Mati)"
            else -> "Running"
        }

        binding.tvTps.text = String.format(Locale.US, "%.1f%%", f.tpsPercent)
        binding.tvTpsVolts.text = String.format(Locale.US, "%.2f V", f.tpsVolts)

        if (f.ecuOk && f.battV > 0.5f) {
            binding.tvBatt.text = String.format(Locale.US, "%.1f V", f.battV)
            val battCol = when {
                f.battV < 11.2f || f.battV > 15.0f -> R.color.accent_red
                f.battV < 12.0f -> R.color.accent_amber
                f.battV >= 13.2f -> R.color.accent_green
                else -> R.color.text_primary
            }
            binding.tvBatt.setTextColor(ContextCompat.getColor(this, battCol))
            binding.tvBattSub.text = if (f.battV >= 13.2f) "Charging OK" else "Standby"
        } else {
            binding.tvBatt.text = "--"
            binding.tvBatt.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvBattSub.text = "Aki ECU"
        }

        binding.tvTempLabel.text = if (f.tempLabel != "--") "TEMP (${f.tempLabel})" else "TEMP (ECT/EOT)"
        if (f.ecuOk && f.ecuTempC != null) {
            val warnC = if (f.tempLabel == "EOT") 125f else 100f
            binding.tvTemp.text = String.format(Locale.US, "%.1f°C", f.ecuTempC)
            binding.tvTemp.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (f.ecuTempC > warnC) R.color.accent_red else R.color.text_primary
                )
            )
            binding.tvTempSub.text = if (f.ecuTempC > warnC) "OVERHEAT!" else "ECU ${f.tempLabel}"
        } else {
            binding.tvTemp.text = "--"
            binding.tvTemp.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvTempSub.text = "Tidak terbaca"
        }

        binding.tvInj.text = String.format(Locale.US, "%.2f", f.injectorMs)
        binding.tvIgn.text = String.format(Locale.US, "%.1f°", f.ignitionDeg)

        if (f.ecuOk && f.hasIat) {
            binding.tvIat.text = String.format(Locale.US, "%.0f°", f.iatC)
            binding.tvIat.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        } else {
            binding.tvIat.text = "--"
            binding.tvIat.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        if (f.ecuOk && f.hasMap) {
            binding.tvMap.text = String.format(Locale.US, "%.0f", f.mapKpa)
            binding.tvMap.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        } else {
            binding.tvMap.text = "--"
            binding.tvMap.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        updateDtcClearLock()
    }

    private fun renderDiagEvent(ev: DiagEvent) {
        when (ev) {
            is DiagEvent.DtcScan -> {
                dtcScanned = ev.scanned
                dtcActiveCount = ev.activeCount
                dtcStoredCount = ev.storedCount
                val total = ev.activeCount + ev.storedCount

                binding.tvDtcBadge.text = if (!ev.scanned) "BELUM SCAN" else "$total ERROR"
                binding.tvDtcBadge.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (!ev.scanned) R.color.text_secondary else if (total == 0) R.color.accent_green else R.color.accent_red
                    )
                )

                binding.tvDtcBanner.visibility = View.VISIBLE
                binding.tvDtcBanner.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (!ev.ok) R.color.accent_red else if (total == 0) R.color.accent_green else R.color.accent_amber
                    )
                )
                binding.tvDtcBanner.text = if (ev.ok && total == 0) {
                    "ECU Bersih — 0 Error Terdeteksi"
                } else {
                    "${ev.message} (Aktif: ${ev.activeCount}, Riwayat: ${ev.storedCount})"
                }

                renderDtcCards(ev.activeList + ev.storedList)
                updateDtcClearLock()
            }

            is DiagEvent.DtcClear -> {
                binding.tvDtcBanner.visibility = View.VISIBLE
                binding.tvDtcBanner.setTextColor(
                    ContextCompat.getColor(this, if (ev.ok) R.color.accent_green else R.color.accent_red)
                )
                binding.tvDtcBanner.text = "[${ev.statusCode}] ${ev.message}"
                Toast.makeText(this, ev.message, Toast.LENGTH_LONG).show()
                updateDtcClearLock()
            }

            is DiagEvent.BufferCleared -> {
                binding.tvRecStatus.text = "Data lokal HP & RAM Ring Buffer ESP32 dibersihkan (seq = 0)."
                Toast.makeText(this, "ESP32 Buffer ACK: ${ev.message}", Toast.LENGTH_SHORT).show()
            }

            is DiagEvent.RescanResult -> {
                binding.tvDtcBanner.visibility = View.VISIBLE
                binding.tvDtcBanner.setTextColor(
                    ContextCompat.getColor(this, if (ev.ok) R.color.accent_green else R.color.accent_amber)
                )
                binding.tvDtcBanner.text = "${ev.message} (Profil: ${ev.profile}, Table: ${ev.tableHex}, ECM: ${ev.ecmId})"
            }

            is DiagEvent.StatusInfo -> {
                dtcScanned = ev.dtcScanned
                updateDtcClearLock()
            }

            is DiagEvent.ErrorNotice -> {
                Toast.makeText(this, ev.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderDtcCards(items: List<DtcCodeItem>) {
        val container = binding.dtcListContainer
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (item in items) {
            val itemBinding = ItemDtcCodeBinding.inflate(inflater, container, false)
            itemBinding.tvDtcCode.text = item.code
            itemBinding.tvDtcType.text = if (item.isActive) "ACTIVE (0x74)" else "STORED (0x73)"
            val accent = ContextCompat.getColor(
                this,
                if (item.isActive) R.color.accent_red else R.color.accent_amber
            )
            itemBinding.tvDtcCode.setTextColor(accent)
            itemBinding.tvDtcType.setTextColor(accent)
            itemBinding.tvDtcDesc.text = item.description
            container.addView(itemBinding.root)
        }
    }

    private fun updateDtcClearLock() {
        val connected = bleManager.connState.value == BleConnState.CONNECTED
        val total = dtcActiveCount + dtcStoredCount
        val (canClear, hint) = when {
            !connected -> false to "Hubungkan BLE SPEED32-ECU terlebih dahulu"
            !latestFrame.ecuOk -> false to "ECU belum terkoneksi (nyalakan kunci kontak ON)"
            !dtcScanned -> false to "Klik 1. Scan Error (DTC) terlebih dahulu"
            latestFrame.rpm > 0 -> false to "Matikan mesin (RPM = 0) untuk reset error"
            total == 0 -> false to "ECU bersih (0 error) — tidak perlu reset"
            else -> true to "Siap reset $total kode error (RPM = 0)"
        }
        binding.btnClearDtc.isEnabled = canClear
        binding.tvDtcLockHint.text = hint
        binding.tvDtcLockHint.setTextColor(
            ContextCompat.getColor(this, if (canClear) R.color.accent_green else R.color.accent_amber)
        )
    }

    private fun confirmClearCurrentSession() {
        val st = recorder.getStats()
        if (st.isRecording) {
            Toast.makeText(this, "Hentikan rekaman (Stop Record) dulu sebelum Clear Data.", Toast.LENGTH_SHORT).show()
            return
        }
        val bleNote = if (bleManager.connState.value == BleConnState.CONNECTED) {
            "\n\nPerintah CLEAR_BUFFER juga akan dikirim ke ESP32 untuk mereset seq = 0."
        } else {
            ""
        }
        AlertDialog.Builder(this)
            .setTitle("Clear Data Sesi Saat Ini?")
            .setMessage("Hapus ${st.rowCount} baris rekaman (${String.format(Locale.US, "%.1f KB", st.estimatedBytes / 1024.0)}) dari buffer & cache HP?$bleNote\n\nPastikan file sudah di-Export CSV bila masih dibutuhkan.")
            .setPositiveButton("Clear Data") { _, _ ->
                recorder.clearCurrentSession()
                lastExportedFile = null
                binding.tvRecoverNotice.visibility = View.GONE
                binding.tvRecStatus.text = "Buffer sesi dibersihkan (0 baris)."
                if (bleManager.connState.value == BleConnState.CONNECTED) {
                    bleManager.sendCommand(BleConstants.CMD_CLEAR_BUFFER)
                }
                refreshRecorderStatsUI()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun confirmDeleteSavedFile(item: SavedCsvFile) {
        AlertDialog.Builder(this)
            .setTitle("Hapus File Riwayat?")
            .setMessage("Hapus ${item.name} dari daftar riwayat aplikasi?")
            .setPositiveButton("Hapus") { _, _ ->
                recorder.deleteSavedFile(item)
                refreshSavedFilesList()
                Toast.makeText(this, "File dihapus.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun confirmClearDtc() {
        val total = dtcActiveCount + dtcStoredCount
        AlertDialog.Builder(this)
            .setTitle("Reset Error ECU (Clear DTC)?")
            .setMessage("Hapus $total kode error ($dtcActiveCount aktif, $dtcStoredCount riwayat) dari memori ECU menggunakan perintah standar Honda (72 05 60 03 26)?\n\nPastikan kunci kontak ON dan mesin MATI (RPM = 0).")
            .setPositiveButton("Ya, Reset Error") { _, _ ->
                binding.tvDtcBanner.visibility = View.VISIBLE
                binding.tvDtcBanner.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
                binding.tvDtcBanner.text = "Mengirim CLEAR_DTC & memverifikasi ulang..."
                bleManager.sendCommand(BleConstants.CMD_CLEAR_DTC)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun shareFile(file: File) {
        if (!file.exists()) {
            Toast.makeText(this, "File tidak ditemukan.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = recorder.getShareUri(file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "SPEED32 Telemetry ${file.name}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Bagikan CSV SPEED32"))
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membagikan file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshRecorderStatsUI() {
        val st = recorder.getStats()
        val m = st.durationSec / 60
        val s = st.durationSec % 60
        binding.tvRecDuration.text = String.format(Locale.US, "%02d:%02d", m, s)
        binding.tvRecRows.text = st.rowCount.toString()
        binding.tvRecHz.text = String.format(Locale.US, "%.1f Hz", st.actualHz)
        binding.tvRecSize.text = String.format(Locale.US, "%.1f KB", st.estimatedBytes / 1024.0)
        binding.tvRecDrop.text = st.droppedSeq.toString()
        binding.tvRecDrop.setTextColor(
            ContextCompat.getColor(
                this,
                if (st.droppedSeq == 0L) R.color.accent_green else R.color.accent_amber
            )
        )

        binding.tvRecBadge.text = if (st.isRecording) "REC \u25CF" else "IDLE"
        binding.tvRecBadge.setTextColor(
            ContextCompat.getColor(this, if (st.isRecording) R.color.accent_red else R.color.text_secondary)
        )

        binding.btnStartRec.isEnabled = !st.isRecording
        binding.btnStopRec.isEnabled = st.isRecording
        binding.btnExportCsv.isEnabled = st.rowCount > 0
        binding.btnShareCsv.isEnabled = st.rowCount > 0

        binding.btnClearData.isEnabled = !st.isRecording && (st.rowCount > 0 || bleManager.connState.value == BleConnState.CONNECTED)
    }

    private fun refreshSavedFilesList() {
        val list = recorder.listSavedFiles()
        filesAdapter.submitList(list)
        binding.tvNoHistory.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun startRecBlink() {
        stopRecBlink()
        recBlinkAnim = AlphaAnimation(1.0f, 0.3f).apply {
            duration = 550
            repeatMode = Animation.REVERSE
            repeatCount = Animation.INFINITE
        }
        binding.tvRecBadge.startAnimation(recBlinkAnim)
    }

    private fun stopRecBlink() {
        binding.tvRecBadge.clearAnimation()
        recBlinkAnim = null
    }

    private fun requiredBlePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun requestPermissionsAndConnect() {
        val missing = requiredBlePermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            proceedBleConnect()
        }
    }

    private fun proceedBleConnect() {
        if (!bleManager.isBluetoothEnabled()) {
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
            Toast.makeText(
                this,
                "Aktifkan Location/GPS HP agar scan BLE bekerja di Android 8–11.",
                Toast.LENGTH_LONG
            ).show()
        }
        bleManager.connect()
    }

    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}
