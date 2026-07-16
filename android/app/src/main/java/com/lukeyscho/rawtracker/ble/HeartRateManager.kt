package com.lukeyscho.rawtracker.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Connects to any standard Bluetooth SIG Heart Rate Profile strap
 * (Polar H10/H9, Garmin HRM-Pro, Wahoo TICKR, ...).
 *
 * Profile details:
 *   Heart Rate Service          0x180D
 *   Heart Rate Measurement char 0x2A37  (NOTIFY)
 *   Client Char Config Desc     0x2902  (write 0x01,0x00 to enable notify)
 *
 * Flags byte of 0x2A37 (bit 0): 0 = HR is uint8, 1 = HR is uint16.
 *
 * Lifecycle: owned by RunTrackingService, so the GATT connection lives
 * inside the foreground service and survives screen-off / app-switch.
 * Auto-reconnects if the strap drops (sweat, range, battery flicker).
 */
@SuppressLint("MissingPermission") // BLUETOOTH_SCAN / CONNECT are checked by caller before start()
class HeartRateManager(private val context: Context) {

    companion object {
        private const val TAG = "HeartRateManager"
        val HR_SERVICE_UUID: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT_UUID: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val CCC_DESCRIPTOR_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val SCAN_TIMEOUT_MS = 30_000L
        private const val RECONNECT_DELAY_MS = 2_000L
    }

    sealed interface ConnectionState {
        data object Disconnected : ConnectionState
        data object Scanning : ConnectionState
        data class Connecting(val deviceName: String?) : ConnectionState
        data class Connected(val deviceName: String?) : ConnectionState
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _heartRate = MutableStateFlow<Int?>(null)
    val heartRate: StateFlow<Int?> = _heartRate

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var targetDevice: BluetoothDevice? = null
    private var shouldReconnect = false
    private var scanning = false

    // ------------------------------------------------------------------ scan

    /** Scan for the first advertising HR strap and connect to it. */
    fun scanAndConnect() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled || scanning) return

        shouldReconnect = true
        scanning = true
        _connectionState.value = ConnectionState.Scanning

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(HR_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        adapter.bluetoothLeScanner?.startScan(listOf(filter), settings, scanCallback)
        mainHandler.postDelayed({ if (scanning) stopScan(timedOut = true) }, SCAN_TIMEOUT_MS)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            Log.i(TAG, "Found HRM: ${result.device.name ?: result.device.address}")
            stopScan(timedOut = false)
            connect(result.device)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            stopScan(timedOut = true)
        }
    }

    private fun stopScan(timedOut: Boolean) {
        if (!scanning) return
        scanning = false
        bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        if (timedOut) _connectionState.value = ConnectionState.Disconnected
    }

    // --------------------------------------------------------------- connect

    private fun connect(device: BluetoothDevice) {
        targetDevice = device
        _connectionState.value = ConnectionState.Connecting(device.name)
        gatt = device.connectGatt(
            context,
            /* autoConnect = */ false,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(TAG, "GATT connected, discovering services")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.w(TAG, "GATT disconnected (status=$status)")
                    _heartRate.value = null
                    g.close()
                    gatt = null
                    if (shouldReconnect && targetDevice != null) {
                        _connectionState.value = ConnectionState.Connecting(targetDevice?.name)
                        mainHandler.postDelayed(
                            { targetDevice?.let { connect(it) } },
                            RECONNECT_DELAY_MS
                        )
                    } else {
                        _connectionState.value = ConnectionState.Disconnected
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val characteristic = g.getService(HR_SERVICE_UUID)
                ?.getCharacteristic(HR_MEASUREMENT_UUID)
            if (characteristic == null) {
                Log.e(TAG, "HR characteristic not found — not a standard strap?")
                disconnect()
                return
            }
            enableNotifications(g, characteristic)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && d.uuid == CCC_DESCRIPTOR_UUID) {
                _connectionState.value = ConnectionState.Connected(g.device.name)
                Log.i(TAG, "HR notifications enabled")
            }
        }

        // API 33+ callback (value passed directly)
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == HR_MEASUREMENT_UUID) parseHeartRate(value)
        }

        // Pre-API-33 callback
        @Deprecated("Pre-T callback")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                characteristic.uuid == HR_MEASUREMENT_UUID
            ) {
                @Suppress("DEPRECATION")
                characteristic.value?.let { parseHeartRate(it) }
            }
        }
    }

    private fun enableNotifications(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(c, true)
        val descriptor = c.getDescriptor(CCC_DESCRIPTOR_UUID) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    /**
     * Heart Rate Measurement parsing (Bluetooth SIG spec):
     *   byte 0        flags
     *     bit 0: 0 -> HR uint8 at byte 1
     *            1 -> HR uint16 LE at bytes 1..2
     *   (energy expended / RR intervals may follow — ignored, per app philosophy)
     */
    private fun parseHeartRate(value: ByteArray) {
        if (value.isEmpty()) return
        val flags = value[0].toInt()
        val bpm = if (flags and 0x01 == 0) {
            value.getOrNull(1)?.toInt()?.and(0xFF)
        } else {
            if (value.size >= 3)
                (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
            else null
        }
        if (bpm != null && bpm in 25..250) _heartRate.value = bpm
    }

    // ------------------------------------------------------------ teardown

    fun disconnect() {
        shouldReconnect = false
        stopScan(timedOut = false)
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        targetDevice = null
        _heartRate.value = null
        _connectionState.value = ConnectionState.Disconnected
    }
}