package com.speed32.ecu.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.speed32.ecu.model.BleConnState
import com.speed32.ecu.model.BleConstants
import com.speed32.ecu.model.DiagEvent
import com.speed32.ecu.model.TelemetryFrame
import com.speed32.ecu.model.TelemetryParser
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

@SuppressLint("MissingPermission")
class Speed32BleManager(private val appContext: Context) {

    companion object {
        private const val TAG = "Speed32Ble"
        private const val SCAN_TIMEOUT_MS = 12_000L
        private const val RECONNECT_DELAY_MS = 2_500L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val btAdapter: BluetoothAdapter? get() = btManager.adapter

    private val _connState = MutableStateFlow(BleConnState.DISCONNECTED)
    val connState: StateFlow<BleConnState> = _connState.asStateFlow()

    private val _telemetry = MutableSharedFlow<TelemetryFrame>(extraBufferCapacity = 64)
    val telemetry: SharedFlow<TelemetryFrame> = _telemetry.asSharedFlow()

    private val _diagEvents = MutableSharedFlow<DiagEvent>(extraBufferCapacity = 16)
    val diagEvents: SharedFlow<DiagEvent> = _diagEvents.asSharedFlow()

    private val _statusMessage = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val statusMessage: SharedFlow<String> = _statusMessage.asSharedFlow()

    private var gatt: BluetoothGatt? = null
    private var lastDevice: BluetoothDevice? = null
    private var charTelemetry: BluetoothGattCharacteristic? = null
    private var charCommand: BluetoothGattCharacteristic? = null
    private var charDiagResp: BluetoothGattCharacteristic? = null

    private var isScanning = false
    private var userRequestedDisconnect = false
    private var subscribeStage = 0

    private val scanTimeoutRunnable = Runnable {
        if (isScanning) {
            stopScanInternal()
            if (!userRequestedDisconnect && _connState.value == BleConnState.RECONNECTING) {
                scheduleReconnect()
            } else {
                _connState.value = BleConnState.DISCONNECTED
                _statusMessage.tryEmit("SPEED32-ECU tidak ditemukan. Pastikan ESP32 menyala.")
            }
        }
    }

    private val reconnectRunnable = Runnable {
        if (userRequestedDisconnect) return@Runnable
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            scheduleReconnect()
            return@Runnable
        }
        val dev = lastDevice
        if (dev != null) {
            _connState.value = BleConnState.RECONNECTING
            connectToDevice(dev)
        } else {
            startScanInternal(reconnecting = true)
        }
    }

    fun isBluetoothEnabled(): Boolean = btAdapter?.isEnabled == true

    fun connect() {
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            _statusMessage.tryEmit("Bluetooth belum aktif. Nyalakan Bluetooth terlebih dahulu.")
            return
        }
        userRequestedDisconnect = false
        mainHandler.removeCallbacks(reconnectRunnable)
        closeGattInternal()
        startScanInternal(reconnecting = false)
    }

    fun disconnect() {
        userRequestedDisconnect = true
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        stopScanInternal()
        closeGattInternal()
        _connState.value = BleConnState.DISCONNECTED
    }

    fun sendCommand(command: String): Boolean {
        val activeGatt = gatt ?: return false
        val ch = charCommand ?: return false
        if (_connState.value != BleConnState.CONNECTED) return false

        val bytes = command.toByteArray(Charsets.UTF_8)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val res = activeGatt.writeCharacteristic(
                    ch,
                    bytes,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                )
                res == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                ch.value = bytes
                @Suppress("DEPRECATION")
                activeGatt.writeCharacteristic(ch)
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendCommand failed: ${e.message}")
            false
        }
    }

    fun destroy() {
        disconnect()
    }

    private fun startScanInternal(reconnecting: Boolean) {
        val scanner = btAdapter?.bluetoothLeScanner
        if (scanner == null) {
            _connState.value = BleConnState.DISCONNECTED
            _statusMessage.tryEmit("BLE Scanner tidak tersedia pada perangkat ini.")
            return
        }
        stopScanInternal()

        _connState.value = if (reconnecting) BleConnState.RECONNECTING else BleConnState.SCANNING
        isScanning = true

        val filters = listOf(
            ScanFilter.Builder().setDeviceName(BleConstants.DEVICE_NAME).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner.startScan(filters, settings, scanCallback)
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.e(TAG, "startScan error: ${e.message}")
            isScanning = false
            _connState.value = BleConnState.DISCONNECTED
            _statusMessage.tryEmit("Gagal memulai scan BLE: ${e.message}")
        }
    }

    private fun stopScanInternal() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        if (!isScanning) return
        isScanning = false
        try {
            btAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = result.scanRecord?.deviceName ?: device.name
            val hasService = result.scanRecord?.serviceUuids?.any { it.uuid == BleConstants.SERVICE_UUID } == true

            if (name == BleConstants.DEVICE_NAME || hasService) {
                stopScanInternal()
                lastDevice = device
                connectToDevice(device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            _statusMessage.tryEmit("Scan BLE gagal (kode $errorCode)")
            if (!userRequestedDisconnect) {
                scheduleReconnect()
            } else {
                _connState.value = BleConnState.DISCONNECTED
            }
        }
    }

    private fun connectToDevice(device: BluetoothDevice) {
        closeGattInternal()
        if (_connState.value != BleConnState.RECONNECTING) {
            _connState.value = BleConnState.CONNECTING
        }
        subscribeStage = 0
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGattInternal() {
        charTelemetry = null
        charCommand = null
        charDiagResp = null
        subscribeStage = 0
        try {
            gatt?.disconnect()
        } catch (_: Exception) {
        }
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private fun scheduleReconnect() {
        if (userRequestedDisconnect) return
        _connState.value = BleConnState.RECONNECTING
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
    }

    private fun enableNotification(activeGatt: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean {
        val okLocal = activeGatt.setCharacteristicNotification(ch, true)
        if (!okLocal) return false
        val cccd = ch.getDescriptor(BleConstants.CCCD_UUID) ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activeGatt.writeDescriptor(
                    cccd,
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                activeGatt.writeDescriptor(cccd)
            }
        } catch (e: Exception) {
            Log.e(TAG, "enableNotification failed: ${e.message}")
            false
        }
    }

    private fun handleIncomingPayload(uuid: java.util.UUID, bytes: ByteArray) {
        val text = String(bytes, Charsets.UTF_8)
        when (uuid) {
            BleConstants.CHAR_TELEMETRY_UUID -> {
                TelemetryParser.parseTelemetry(text)?.let { _telemetry.tryEmit(it) }
            }
            BleConstants.CHAR_DIAG_RESP_UUID -> {
                TelemetryParser.parseDiagResponse(text)?.let { _diagEvents.tryEmit(it) }
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(activeGatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "Connected to SPEED32-ECU, requesting MTU ${BleConstants.REQUESTED_MTU}")
                val requested = activeGatt.requestMtu(BleConstants.REQUESTED_MTU)
                if (!requested) {
                    activeGatt.discoverServices()
                }
            } else {
                Log.w(TAG, "Disconnected (status=$status, state=$newState)")
                closeGattInternal()
                if (userRequestedDisconnect) {
                    _connState.value = BleConnState.DISCONNECTED
                } else {
                    _statusMessage.tryEmit("Koneksi BLE terputus — mencoba reconnect otomatis...")
                    scheduleReconnect()
                }
            }
        }

        override fun onMtuChanged(activeGatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
            activeGatt.discoverServices()
        }

        override fun onServicesDiscovered(activeGatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _statusMessage.tryEmit("Discover GATT service gagal ($status)")
                scheduleReconnect()
                return
            }
            val service = activeGatt.getService(BleConstants.SERVICE_UUID)
            if (service == null) {
                _statusMessage.tryEmit("Service SPEED32 tidak ditemukan pada perangkat.")
                disconnect()
                return
            }

            charTelemetry = service.getCharacteristic(BleConstants.CHAR_TELEMETRY_UUID)
            charCommand = service.getCharacteristic(BleConstants.CHAR_COMMAND_UUID)
            charDiagResp = service.getCharacteristic(BleConstants.CHAR_DIAG_RESP_UUID)

            val telemCh = charTelemetry
            if (telemCh != null) {
                subscribeStage = 1
                if (!enableNotification(activeGatt, telemCh)) {
                    _statusMessage.tryEmit("Gagal subscribe CHAR_TELEMETRY")
                }
            }
        }

        override fun onDescriptorWrite(
            activeGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (subscribeStage == 1) {
                val diagCh = charDiagResp
                if (diagCh != null) {
                    subscribeStage = 2
                    enableNotification(activeGatt, diagCh)
                    return
                }
            }
            if (subscribeStage == 2 || charDiagResp == null) {
                subscribeStage = 3
                _connState.value = BleConnState.CONNECTED
                _statusMessage.tryEmit("Terhubung ke SPEED32-ECU (BLE 10 Hz aktif)")

                mainHandler.postDelayed({ sendCommand(BleConstants.CMD_GET_STATUS) }, 150L)
            }
        }

        override fun onCharacteristicChanged(
            activeGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncomingPayload(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            activeGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: return
            handleIncomingPayload(characteristic.uuid, bytes)
        }
    }
}
