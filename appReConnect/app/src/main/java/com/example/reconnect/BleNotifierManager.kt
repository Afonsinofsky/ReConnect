package com.example.reconnect

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class BleConnectionState(val label: String) {
    DISCONNECTED("BLE: Desconectado"),
    NO_PERMISSION("BLE: Sem permissão Bluetooth"),
    BLUETOOTH_OFF("BLE: Bluetooth desligado"),
    SCANNING("BLE: A procurar ESP..."),
    CONNECTING("BLE: A ligar ao ESP..."),
    CONNECTED("BLE: Conectado"),
}

class BleNotifierManager(context: Context) {

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private val bluetoothLeScanner get() = bluetoothAdapter?.bluetoothLeScanner
    private val mainHandler = Handler(Looper.getMainLooper())

    // UUIDs correspondentes ao Nordic UART Service configurado no ESP32-C6
    private val serviceUuid = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    private val characteristicUuidRx = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")

    private var bluetoothGatt: BluetoothGatt? = null
    private var targetCharacteristic: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private var isConnecting = false

    // Fila simples para não perder o slot se o BLE ainda estiver a ligar
    @Volatile
    private var pendingSlot: Int? = null

    private val _connectionState = MutableStateFlow(BleConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow<String?>(null)
    val connectedDeviceName: StateFlow<String?> = _connectedDeviceName.asStateFlow()

    private val _lastSentSlot = MutableStateFlow<Int?>(null)
    val lastSentSlot: StateFlow<Int?> = _lastSentSlot.asStateFlow()

    private val reconnectRunnable = Runnable {
        if ((bluetoothGatt == null) && (targetCharacteristic == null)) {
            scanAndConnect()
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (isConnecting && (targetCharacteristic == null)) {
            Log.w("BLE", "Timeout ao ligar ao ESP — a reiniciar scan...")
            closeGattSafely()
            _connectionState.value = BleConnectionState.DISCONNECTED
            scheduleReconnect(1_000L)
        }
    }

    private fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) &&
                (ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!hasBlePermissions()) return
            if (isConnecting || (targetCharacteristic != null)) return

            val device = result.device
            val targetName = PhoneMapping.getEffectiveDeviceName(appContext)
            val scanRecordName = result.scanRecord?.deviceName
            val cachedName = device.name
            val hasServiceUuid = result.scanRecord?.serviceUuids
                ?.contains(ParcelUuid(serviceUuid)) == true

            val nameMatches = scanRecordName.equals(targetName, ignoreCase = true) ||
                cachedName.equals(targetName, ignoreCase = true)

            // Aceita se o nome coincidir, OU se tiver o UUID do serviço quando:
            // - o dispositivo não anunciou nome no pacote BLE (ex.: NimBLE v2 sem setName), ou
            // - o utilizador está com o nome padrão configurado.
            val matchesDevice = nameMatches ||
                (hasServiceUuid && (scanRecordName.isNullOrBlank() || (targetName == PhoneMapping.DEFAULT_DEVICE_NAME)))

            if (matchesDevice) {
                val displayName = scanRecordName ?: cachedName ?: device.address
                Log.d("BLE", "ESP encontrado: ${device.address} (nome=$displayName, uuid=$hasServiceUuid)")
                stopScanSafely()
                closeGattSafely()
                isConnecting = true
                _connectedDeviceName.value = displayName
                _connectionState.value = BleConnectionState.CONNECTING
                mainHandler.postDelayed(connectTimeoutRunnable, 10_000L)
                @Suppress("DEPRECATION")
                bluetoothGatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            _connectionState.value = BleConnectionState.DISCONNECTED
            Log.e("BLE", "Falha ao iniciar scan BLE: código $errorCode")
            scheduleReconnect(2_000L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanSafely() {
        if (!isScanning) return
        isScanning = false
        if (hasBlePermissions()) {
            try {
                bluetoothLeScanner?.stopScan(scanCallback)
            } catch (e: SecurityException) {
                Log.w("BLE", "Sem permissão para parar scan: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGattSafely() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        isConnecting = false
        targetCharacteristic = null
        val gatt = bluetoothGatt
        bluetoothGatt = null
        if ((gatt != null) && hasBlePermissions()) {
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: SecurityException) {
                Log.w("BLE", "Erro ao fechar GATT: ${e.message}")
            }
        }
    }

    private fun scheduleReconnect(delayMs: Long = 1_500L) {
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    // Procurar e ligar ao ESP32-C6
    @SuppressLint("MissingPermission")
    fun scanAndConnect() {
        mainHandler.removeCallbacks(reconnectRunnable)

        if ((bluetoothGatt != null) && (targetCharacteristic != null)) {
            _connectionState.value = BleConnectionState.CONNECTED
            return
        }
        if (isScanning || isConnecting) return

        val adapter = bluetoothAdapter
        if ((adapter == null) || !adapter.isEnabled) {
            _connectionState.value = BleConnectionState.BLUETOOTH_OFF
            return
        }
        if (!hasBlePermissions()) {
            _connectionState.value = BleConnectionState.NO_PERMISSION
            return
        }

        val scanner = bluetoothLeScanner
        if (scanner == null) {
            _connectionState.value = BleConnectionState.BLUETOOTH_OFF
            return
        }

        try {
            val targetName = PhoneMapping.getEffectiveDeviceName(appContext)
            // Filtros permitem que o scan continue a funcionar mesmo com o ecrã desligado
            val filters = listOf(
                ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceUuid)).build(),
                ScanFilter.Builder().setDeviceName(targetName).build(),
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            isScanning = true
            _connectedDeviceName.value = null
            _connectionState.value = BleConnectionState.SCANNING
            scanner.startScan(filters, settings, scanCallback)
            Log.d("BLE", "Scan BLE iniciado para '$targetName'")
        } catch (e: SecurityException) {
            isScanning = false
            _connectionState.value = BleConnectionState.NO_PERMISSION
            Log.e("BLE", "Erro de permissão ao iniciar scan BLE: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (!hasBlePermissions()) return

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d("BLE", "Conectado ao GATT (status=$status). A descobrir serviços...")
                bluetoothGatt = gatt
                if (!gatt.discoverServices()) {
                    Log.w("BLE", "Falha ao iniciar descoberta de serviços.")
                    closeGattSafely()
                    _connectionState.value = BleConnectionState.DISCONNECTED
                    scheduleReconnect()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d("BLE", "Desconectado do ESP (status=$status). A reagendar scan...")
                closeGattSafely()
                _connectedDeviceName.value = null
                _connectionState.value = BleConnectionState.DISCONNECTED
                scheduleReconnect()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            isConnecting = false

            if (status == BluetoothGatt.GATT_SUCCESS) {
                val service = gatt.getService(serviceUuid)
                val rxChar = service?.getCharacteristic(characteristicUuidRx)
                targetCharacteristic = rxChar
                if (rxChar != null) {
                    _connectionState.value = BleConnectionState.CONNECTED
                    Log.d("BLE", "Pronto para enviar slots (0-9) para o ESP.")
                    val queued = pendingSlot
                    pendingSlot = null
                    queued?.let { sendSlot(it) }
                    return
                }
                Log.w("BLE", "Serviço encontrado, mas característica RX não existe.")
            } else {
                Log.w("BLE", "Falha ao descobrir serviços: status=$status")
            }

            closeGattSafely()
            _connectedDeviceName.value = null
            _connectionState.value = BleConnectionState.DISCONNECTED
            scheduleReconnect(2_000L)
        }
    }

    // Envia apenas o número do slot (0-9) para o ESP32-C6
    @SuppressLint("MissingPermission")
    fun sendSlot(slot: Int) {
        val gatt = bluetoothGatt
        val characteristic = targetCharacteristic

        if ((gatt == null) || (characteristic == null)) {
            Log.w("BLE", "GATT ainda não ligado — a guardar slot $slot e iniciar ligação...")
            pendingSlot = slot
            scanAndConnect()
            return
        }

        if (!hasBlePermissions()) {
            _connectionState.value = BleConnectionState.NO_PERMISSION
            return
        }

        val bytes = slot.toString().toByteArray(Charsets.UTF_8)
        val writeType = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        val writeInitiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, bytes, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = bytes
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }

        if (writeInitiated) {
            _lastSentSlot.value = slot
            Log.d("BLE", "Slot enviado via BLE: $slot")
        } else {
            Log.w("BLE", "Falha ao escrever slot $slot via BLE — a guardar na fila e reconectar...")
            pendingSlot = slot
            restartScan()
        }
    }

    /** Reinicia a ligação BLE quando o utilizador altera o nome do dispositivo ESP. */
    fun restartScan() {
        mainHandler.removeCallbacks(reconnectRunnable)
        stopScanSafely()
        closeGattSafely()
        _connectedDeviceName.value = null
        _connectionState.value = BleConnectionState.DISCONNECTED
        scanAndConnect()
    }
}
