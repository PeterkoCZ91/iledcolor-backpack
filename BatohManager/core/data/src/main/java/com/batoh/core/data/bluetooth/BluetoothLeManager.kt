package com.batoh.core.data.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import com.batoh.core.common.LastPanelSize
import com.batoh.core.data.bluetooth.ipixel.IPixelAdvertisement
import com.batoh.core.data.bluetooth.ipixel.IPixelProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BluetoothLeManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter
    private val connectionPreferences = context.getSharedPreferences("backpack_connection", Context.MODE_PRIVATE)
    
    private val _scannedDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    val scannedDevices = _scannedDevices.asStateFlow()

    // Adapter on/off, so the UI can offer to turn Bluetooth on instead of failing silently
    private val _bluetoothEnabled = MutableStateFlow(adapter?.isEnabled == true)
    val bluetoothEnabled = _bluetoothEnabled.asStateFlow()

    init {
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_OFF) {
                    scanCallback = null
                    _scannedDevices.value = emptyList()
                    _nearbyPanels.value = emptyList()
                    if (gatt == null) _connectionStatus.value = "Disconnected"
                }
                if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF) {
                    _bluetoothEnabled.value = state == BluetoothAdapter.STATE_ON
                }
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus = _connectionStatus.asStateFlow()
    
    private val _servicesLog = MutableStateFlow<String>("")
    val servicesLog = _servicesLog.asStateFlow()
    
    // Ack Flow
    private val _lastAckIndex = MutableStateFlow<Int>(-1)
    val lastAckIndex = _lastAckIndex.asStateFlow()

    /** Every data-chunk ACK as (index, status); lets a pipelined upload see all ACKs, not just the latest. */
    private val _ackEvents = MutableSharedFlow<Pair<Int, Int>>(extraBufferCapacity = 512)
    val ackEvents = _ackEvents.asSharedFlow()

    private val commandMutex = Mutex()
    private val pendingCommand = PendingCommandResponse()

    // Auth response: stores last AE02 notification payload for auth handshake
    private val _lastAuthResponse = MutableStateFlow<ByteArray?>(null)
    val lastAuthResponse = _lastAuthResponse.asStateFlow()

    // Auth responses as events — writeAuthSuspend subscribes BEFORE writing so a fast
    // response can't be missed, and a stale response from a previous step can't be reused
    private val _authResponses = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)

    // Status byte (data[8]) of the most recent data-chunk ACK; only 0x01 means OK
    @Volatile
    var lastAckStatus: Int = -1
        private set

    // Negotiated ATT MTU — data chunk size is mtu - 25 (487 B at MTU 512)
    val mtu: Int get() = gattMachine.mtu

    // Auth completed flag — auth is per-connection, skip on subsequent uploads
    @Volatile
    private var _authCompleted = false
    val authCompleted: Boolean get() = _authCompleted

    // BLE log ring buffer (200 entries max) for in-app debugging
    private val _bleLog = MutableStateFlow<List<String>>(emptyList())
    val bleLog = _bleLog.asStateFlow()

    fun addBleLog(entry: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        val line = "[$ts] $entry"
        val current = _bleLog.value.toMutableList()
        current.add(line)
        if (current.size > 200) current.removeAt(0)
        _bleLog.value = current
    }


    private var scanCallback: ScanCallback? = null

    // Capabilities from the backpack's advertisement (funCode etc.). Cached per address because
    // direct connects skip scanning; null until the target has been seen in any scan.
    private val _advertisement = MutableStateFlow(targetAddress()?.let(::cachedAdvertisement))
    val advertisement = _advertisement.asStateFlow()
    private var capabilityScan: ScanCallback? = null
    // Advertised name of the target ("iledcolor-XXXX"), cached per address like the advertisement.
    private val _deviceName = MutableStateFlow(targetAddress()?.let { connectionPreferences.getString("name_$it", null) })
    val deviceName = _deviceName.asStateFlow()

    // Supported panels (backpacks and iPixel panels) seen by startScan(), one entry per address.
    private val _nearbyPanels = MutableStateFlow<List<NearbyPanel>>(emptyList())
    val nearbyPanels: StateFlow<List<NearbyPanel>> = _nearbyPanels.asStateFlow()
    // Panels the user picked in GifPack ("my panels"); refreshed whenever a picked flag or a panel's type changes.
    private val _myPanels = MutableStateFlow<List<MyPanel>>(emptyList())
    val myPanels: StateFlow<List<MyPanel>> = _myPanels.asStateFlow()
    init { refreshMyPanels() }
    // Family and size of the connected panel; null until Ready (and for an iPixel panel of unknown type).
    private val _connectedPanel = MutableStateFlow<PanelSpec?>(null)
    val connectedPanel: StateFlow<PanelSpec?> = _connectedPanel.asStateFlow()
    // FA03 notifications of a connected iPixel panel; never mixed with the backpack's A953/AE02 frames.
    private val _ipixelNotifications = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
    val ipixelNotifications: SharedFlow<ByteArray> = _ipixelNotifications.asSharedFlow()
    /** Family of the current connection, known from service discovery on (before [connectedPanel] for an iPixel panel). */
    val currentFamily: PanelFamily? get() = gattMachine.connectedFamily
    /** Address of the current GATT connection; null when disconnected. */
    val connectedAddress: String? get() = gatt?.device?.address
    // Type bytes advertised by iPixel panels in this session (the info reply may correct them).
    private val ipixelScanTypes = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // Nearby devices' names/addresses are logged only in debuggable builds (privacy in release logcat).
    private val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Last backpack this phone connected to; null until the first successful connection. */
    private fun targetAddress(): String? =
        connectionPreferences.getString("last_device_address", null)
            ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }

    private fun cachedAdvertisement(address: String): BackpackAdvertisement? =
        connectionPreferences.getString("adv_$address", null)?.let { hex ->
            runCatching { BackpackAdvertisement.parse(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) }.getOrNull()
        }

    /** Stored raw scan record of the target backpack (read-only, for diagnostics); null when never seen. */
    fun storedScanRecord(): ByteArray? = targetAddress()
        ?.let { connectionPreferences.getString("adv_$it", null) }
        ?.let { hex -> runCatching { hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull() }

    /** Parses and caches a scan record; returns true when it belongs to a backpack. */
    private fun rememberAdvertisement(device: BluetoothDevice, record: ByteArray): Boolean {
        val adv = BackpackAdvertisement.parse(record) ?: return false
        val raw = record.joinToString("") { "%02X".format(it) }
        val name = safeDeviceName(device)
        val editor = connectionPreferences.edit().putString("adv_${device.address}", raw)
        if (name != null) editor.putString("name_${device.address}", name)
        editor.apply()
        if (name != null) _deviceName.value = name
        if (_advertisement.value != adv) {
            _advertisement.value = adv
            val info = "ADV $name: funCode=0x%04X version=%d size=%dx%d color=%d customer=%d rotation=%b raw=%s"
                .format(adv.funCode, adv.versionCode, adv.width, adv.height, adv.colorType, adv.customerId, adv.supportsRotation, raw)
            Log.i("BackpackBLE", info)
            addBleLog(info)
        }
        return true
    }

    /** Parses an iPixel scan record; the type byte is persisted only until the info reply confirms one. */
    private fun rememberIPixel(address: String, name: String?, record: ByteArray): IPixelAdvertisement? {
        val adv = IPixelAdvertisement.parse(name, record) ?: return null
        if (ipixelScanTypes.put(address, adv.typeByte) != adv.typeByte) {
            addBleLog("ADV iPixel: type=0x%02X".format(adv.typeByte))
        }
        if (!connectionPreferences.contains("ipixel_type_$address")) {
            connectionPreferences.edit().putInt("ipixel_type_$address", adv.typeByte).apply()
        }
        return adv
    }

    private fun storedFamily(address: String): PanelFamily? =
        connectionPreferences.getString("family_$address", null)
            ?.let { runCatching { PanelFamily.valueOf(it) }.getOrNull() }

    private fun storedIPixelType(address: String): Int? =
        if (connectionPreferences.contains("ipixel_type_$address")) connectionPreferences.getInt("ipixel_type_$address", 0) else null

    private fun ipixelSpec(typeByte: Int): PanelSpec? =
        IPixelProtocol.sizeFor(typeByte)?.let { (w, h) -> PanelSpec(PanelFamily.IPixel, w, h, typeByte in IPixelProtocol.VERIFIED_TYPES) }

    /** Only the 64 x 64 backpack is confirmed on hardware; a missing or empty size falls back to it. */
    private fun backpackSpec(adv: BackpackAdvertisement?): PanelSpec =
        adv?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { PanelSpec(PanelFamily.Backpack, it.width, it.height, it.width == 64 && it.height == 64) }
            ?: PanelSpec.BACKPACK_DEFAULT

    /** Re-reads "my panels" (picked flag true) with each panel's cached name, family and size. */
    private fun refreshMyPanels() {
        _myPanels.value = PickedPanels.addresses(connectionPreferences.all).map { address ->
            val spec = when (storedFamily(address)) {
                PanelFamily.Backpack -> backpackSpec(cachedAdvertisement(address))
                PanelFamily.IPixel -> storedIPixelType(address)?.let(::ipixelSpec)
                null -> null
            }
            MyPanel(address, connectionPreferences.getString("name_$address", null), spec)
        }
    }

    private fun addNearby(panel: NearbyPanel) {
        _nearbyPanels.value = _nearbyPanels.value.filter { it.address != panel.address } + panel
    }

    private fun setConnectedPanel(spec: PanelSpec?) {
        _connectedPanel.value = spec
        if (spec != null) LastPanelSize.write(context, spec.width, spec.height)
    }

    /** Called once the connection is Ready, also via the default-MTU fallback; remembers it as the last panel. */
    @SuppressLint("MissingPermission")
    private fun publishConnectedPanel(address: String, name: String?, family: PanelFamily?) {
        val editor = connectionPreferences.edit().putString("last_device_address", address)
        // iPixel names are not stored by the scan; "my panels" shows this one.
        name?.let { editor.putString("name_$address", it) }
        editor.apply()
        refreshMyPanels()
        setConnectedPanel(when (family) {
            PanelFamily.Backpack -> backpackSpec(cachedAdvertisement(address))
            PanelFamily.IPixel -> storedIPixelType(address)?.let(::ipixelSpec)
            null -> null
        })
    }

    @Volatile
    private var gatt: BluetoothGatt? = null

    private val sessions = java.util.Collections.synchronizedMap(java.util.WeakHashMap<BluetoothGatt, AndroidGattSession>())

    private val gattMachine = GattConnectionMachine(
        retryPolicy = GattRetryPolicy(),
        hasConnectPermission = ::hasConnectPermission,
        isOperationInFlight = { pendingWrite != null },
        schedule = { delayMs, action ->
            val runnable = Runnable(action)
            mainHandler.postDelayed(runnable, delayMs)
            val cancel: () -> Unit = { mainHandler.removeCallbacks(runnable) }
            cancel
        },
        listener = object : GattConnectionMachine.Listener {
            override fun onStatusChanged(status: String) {
                _connectionStatus.value = status
            }

            override fun onLog(message: String) {
                Log.w("BackpackBLE", message)
                addBleLog(message)
            }

            override fun onFamilyDiscovered(session: GattSession, family: PanelFamily) {
                connectionPreferences.edit().putString("family_${session.address}", family.name).apply()
            }

            @SuppressLint("MissingPermission")
            override fun onServicesReady(session: GattSession) {
                val realGatt = (session as? AndroidGattSession)?.gatt ?: return
                val logBuilder = StringBuilder("Services Discovered:\n")
                realGatt.services.forEach { s ->
                    logBuilder.append("S: ${s.uuid}\n")
                    s.characteristics.forEach { c ->
                        logBuilder.append("  C: ${c.uuid} props: ${c.properties}\n")
                    }
                }
                _servicesLog.value = logBuilder.toString()
            }

            override fun onReady(session: GattSession, family: PanelFamily?, mtu: Int) {
                publishConnectedPanel(session.address, session.name, family)
            }

            override fun onDisconnectedCleanup(session: GattSession) {
                val realGatt = (session as? AndroidGattSession)?.gatt
                if (realGatt != null && gatt === realGatt) gatt = null
                _connectedPanel.value = null
                _authCompleted = false
                pendingWrite?.second?.complete(BluetoothGatt.GATT_FAILURE)
                pendingWrite = null
                pendingCommand.disconnect()
            }

            override fun onRetry(session: GattSession, retry: GattRetryPolicy.Retry) {
                if (!hasPermissions()) {
                    _connectionStatus.value = "Disconnected"
                    return
                }
                val device = (session as? AndroidGattSession)?.gatt?.device ?: return
                openGatt(device, retry)
            }

            override fun onNotification(charUuid: UUID, value: ByteArray) {
                handleNotification(charUuid, value)
            }

            override fun onCharacteristicWrite(charUuid: UUID, status: Int) {
                Log.d("BackpackBLE", "onCharacteristicWrite: char=${charUuid.toString().substring(4, 8)} status=$status")
                val pending = pendingWrite
                if (pending != null && pending.first == charUuid) {
                    pending.second.complete(status)
                } else {
                    // Stale callback (after timeout) or callback for a different characteristic —
                    // completing the wrong deferred would attribute this status to the wrong write
                    Log.w("BackpackBLE", "Ignoring unexpected write callback for ${charUuid.toString().substring(4, 8)}")
                }
            }
        }
    )
    
    // Write serialization: writeMutex allows only one GATT write in flight at a time;
    // pendingWrite is completed by onCharacteristicWrite only for the matching characteristic
    private val writeMutex = Mutex()
    @Volatile
    private var pendingWrite: Pair<java.util.UUID, CompletableDeferred<Int>>? = null

    private val discoveryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            when(intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    device?.let {
                        if (debuggable) Log.d("BackpackBLE", "Classic Device Found")
                        addDevice(it)
                    }
                }
            }
        }
    }

    private fun addDevice(device: BluetoothDevice) {
        val currentList = _scannedDevices.value.toMutableList()
        if (currentList.none { it.address == device.address }) {
            currentList.add(device)
            _scannedDevices.value = currentList
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasPermissions()) {
            _connectionStatus.value = "Missing Permissions"
            return
        }
        // Discovery must not overwrite an active connection's state or interrupt a transfer.
        if (gatt != null) return

        if (scanCallback != null) stopScan()
        _nearbyPanels.value = emptyList()

        // 1. Start BLE Scan
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device
                val name = safeDeviceName(device)
                if (debuggable) Log.d("BackpackBLE", "BLE Device Found: $name [${device.address}] RSSI: ${result.rssi}")
                addDevice(device)
                result.scanRecord?.bytes?.let { record ->
                    if (rememberAdvertisement(device, record)) {
                        addNearby(NearbyPanel(device.address, name, backpackSpec(BackpackAdvertisement.parse(record)), result.rssi))
                    } else {
                        rememberIPixel(device.address, name, record)?.let {
                            addNearby(NearbyPanel(device.address, name, ipixelSpec(it.typeByte), result.rssi))
                        }
                    }
                }
            }
            
            override fun onScanFailed(errorCode: Int) {
                Log.e("BackpackBLE", "BLE Scan Failed: $errorCode")
            }
        }
        scanCallback = callback
        try {
            adapter?.bluetoothLeScanner?.startScan(callback)
        } catch (e: SecurityException) {
            Log.w("BackpackBLE", "startScan denied by missing Bluetooth permission", e)
            scanCallback = null
            _connectionStatus.value = "Missing Permissions"
            return
        }
        
        // 2. Start Classic Discovery
        try {
            val filter = android.content.IntentFilter(BluetoothDevice.ACTION_FOUND)
            context.registerReceiver(discoveryReceiver, filter)
            adapter?.startDiscovery()
            Log.d("BackpackBLE", "Started Hybrid Scan (BLE + Classic)")
        } catch (e: Exception) {
            Log.e("BackpackBLE", "Failed to start Classic discovery", e)
        }
        
        _connectionStatus.value = "Scanning (Hybrid)..."
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        // Always clear state and attempt cleanup, even if permission was revoked or BT turned off.
        val activeCallback = scanCallback
        scanCallback = null
        if (activeCallback != null && hasPermissions() && adapter?.isEnabled == true) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(activeCallback) }
                .onFailure { Log.w("BackpackBLE", "stopScan failed", it) }
        }
        
        // Stop Classic
        try {
            if (hasPermissions() && adapter?.isEnabled == true) adapter?.cancelDiscovery()
        } catch (e: Exception) {
            Log.w("BackpackBLE", "cancelDiscovery failed", e)
        }
        try {
            context.unregisterReceiver(discoveryReceiver)
        } catch (e: Exception) {
            // Receiver might not be registered
        }
        
        if (gatt == null && _connectionStatus.value.startsWith("Scanning")) {
            _connectionStatus.value = "Scan Stopped"
        }
    }

    @SuppressLint("MissingPermission")
    fun connectToTarget() {
        if (!hasPermissions() || adapter == null) return
        stopScan()
        if (capabilityScan != null) return
        val address = targetAddress()
        val family = address?.let(::storedFamily)
        val picked = address != null && connectionPreferences.getBoolean("picked_$address", false)
        if (address != null && ConnectTarget.choose(address, family, picked, emptyList()) == null) {
            Log.w("BackpackBLE", "Last panel was not picked in GifPack")
            addBleLog("No picked panel: the last iPixel panel was never picked in GifPack")
            _connectionStatus.value = "Disconnected"
            return
        }
        val ipixel = family == PanelFamily.IPixel
        val cached = address?.takeIf { !ipixel }?.let(::cachedAdvertisement)
        val scanner = adapter.bluetoothLeScanner
        val cachedType = address?.takeIf { ipixel }?.let(::storedIPixelType)
        if (address != null && (cached != null || cachedType != null || scanner == null)) {
            cached?.let { _advertisement.value = it }
            connect(adapter.getRemoteDevice(address))
            return
        }
        if (scanner == null) {
            _connectionStatus.value = "Disconnected"
            return
        }
        // Capabilities live only in the advertisement. With a known backpack, catch it with a short
        // scan filtered to its address; on first use, connect to the first backpack advertising nearby.
        // A picked iPixel panel is caught the same way; on first use iPixel panels are only noted, never chosen.
        _connectionStatus.value = "Connecting (reading capabilities)..."
        var found: BluetoothDevice? = null
        val advertising = mutableListOf<NearbyPanel>()
        lateinit var finish: Runnable
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord?.bytes ?: return
                val device = result.device
                val name = safeDeviceName(device)
                if (address != null && device.address != address) return
                if (rememberAdvertisement(device, record)) {
                    advertising += NearbyPanel(device.address, name, backpackSpec(BackpackAdvertisement.parse(record)), result.rssi)
                    found = device
                    mainHandler.post(finish)
                } else {
                    val adv = rememberIPixel(device.address, name, record) ?: return
                    if (advertising.none { it.address == device.address }) {
                        advertising += NearbyPanel(device.address, name, ipixelSpec(adv.typeByte), result.rssi)
                    }
                    if (ipixel) {
                        found = device
                        mainHandler.post(finish)
                    }
                }
            }
            override fun onScanFailed(errorCode: Int) {
                Log.w("BackpackBLE", "Capability scan failed: $errorCode")
                mainHandler.post(finish)
            }
        }
        // Runs once: on the first backpack advertisement or after the timeout; a disconnect()
        // in between clears capabilityScan and turns it into a no-op.
        finish = Runnable {
            if (capabilityScan !== callback) return@Runnable
            stopCapabilityScan()
            val chosen = ConnectTarget.choose(address, family, picked, advertising)
            val target = chosen?.let { found?.takeIf { d -> d.address == it } ?: adapter.getRemoteDevice(it) }
            if (target != null) {
                connect(target)
            } else {
                val reason = if (advertising.isEmpty()) "No backpack advertising nearby"
                    else "No backpack advertising nearby (iPixel panels connect only after being picked)"
                Log.w("BackpackBLE", reason)
                addBleLog(reason)
                _connectionStatus.value = "Disconnected"
            }
        }
        capabilityScan = callback
        val filters = address?.let { listOf(android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(it).build()) }
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(filters, settings, callback)
        } catch (e: SecurityException) {
            Log.w("BackpackBLE", "Capability scan denied by missing Bluetooth permission", e)
            stopCapabilityScan()
            _connectionStatus.value = "Missing Permissions"
            return
        }
        capabilityTimeout = finish
        mainHandler.postDelayed(finish, if (address != null) CAPABILITY_SCAN_MS else DISCOVERY_SCAN_MS)
    }

    @Volatile private var capabilityTimeout: Runnable? = null

    @SuppressLint("MissingPermission")
    private fun stopCapabilityScan() {
        val callback = capabilityScan ?: return
        capabilityScan = null
        capabilityTimeout?.let(mainHandler::removeCallbacks)
        capabilityTimeout = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(callback) }
    }

    /** User picked [address] in GifPack's panel list: from now on it may be reconnected automatically. */
    @SuppressLint("MissingPermission")
    fun pickPanel(address: String) {
        if (!hasPermissions() || adapter == null || !BluetoothAdapter.checkBluetoothAddress(address)) return
        stopCapabilityScan()
        val family = _nearbyPanels.value.firstOrNull { it.address == address }
            ?.let { it.spec?.family ?: PanelFamily.IPixel }
            ?: storedFamily(address)
        val editor = connectionPreferences.edit().putBoolean(PickedPanels.key(address), true)
            .putString("last_device_address", address)
        if (family != null) editor.putString("family_$address", family.name)
        _nearbyPanels.value.firstOrNull { it.address == address }?.name?.let { editor.putString("name_$address", it) }
        editor.apply()
        refreshMyPanels()
        connect(adapter.getRemoteDevice(address))
    }

    /**
     * "Remove from my panels": clears the picked flag and, if it is the last panel, forgets it as such; the panel's
     * cached data and any connection to it are left alone.
     */
    fun unpickPanel(address: String) {
        val editor = connectionPreferences.edit()
        PickedPanels.unpickKeys(address, connectionPreferences.getString("last_device_address", null)).forEach { editor.remove(it) }
        editor.apply()
        refreshMyPanels()
    }

    /**
     * Connects to [address] for a "send to all my panels" run. Refused (false) unless the user picked it in
     * GifPack; it is never used by the automatic paths, which keep [connectToTarget]'s rules.
     */
    @SuppressLint("MissingPermission")
    fun connectToPicked(address: String): Boolean {
        if (!hasPermissions() || adapter == null || !BluetoothAdapter.checkBluetoothAddress(address)) return false
        if (!connectionPreferences.getBoolean(PickedPanels.key(address), false)) {
            Log.w("BackpackBLE", "Refusing to connect: panel was not picked in GifPack")
            return false
        }
        stopCapabilityScan()
        connect(adapter.getRemoteDevice(address))
        return true
    }

    /** Address the next [connectToTarget] goes to; null when none is stored. */
    fun lastPanelAddress(): String? = targetAddress()

    /** Restores the last panel after a run over several panels, which made each of them "last" in turn. */
    fun restoreLastPanel(address: String?) {
        val editor = connectionPreferences.edit()
        if (address != null) editor.putString("last_device_address", address) else editor.remove("last_device_address")
        editor.apply()
    }

    /**
     * Short low-latency scan filtered to [addresses] (my panels); returns those advertising, early once all were seen.
     * Only stores what a normal scan stores; the found panels also show up in [nearbyPanels].
     */
    @SuppressLint("MissingPermission")
    suspend fun scanForPanels(addresses: Set<String>, timeoutMs: Long = MY_PANELS_SCAN_MS): List<NearbyPanel> {
        val scanner = adapter?.bluetoothLeScanner
        if (!hasPermissions() || scanner == null || addresses.isEmpty()) return emptyList()
        val seen = java.util.concurrent.ConcurrentHashMap<String, NearbyPanel>()
        val allSeen = CompletableDeferred<Unit>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device
                if (device.address !in addresses) return
                val record = result.scanRecord?.bytes ?: return
                val name = safeDeviceName(device)
                val panel = BackpackAdvertisement.parse(record)
                    ?.let { NearbyPanel(device.address, name, backpackSpec(it), result.rssi) }
                    ?: rememberIPixel(device.address, name, record)
                        ?.let { NearbyPanel(device.address, name, ipixelSpec(it.typeByte), result.rssi) }
                    ?: return
                seen[device.address] = panel
                if (seen.keys.containsAll(addresses)) allSeen.complete(Unit)
            }
            override fun onScanFailed(errorCode: Int) {
                Log.w("BackpackBLE", "My-panels scan failed: $errorCode")
                allSeen.complete(Unit)
            }
        }
        val filters = addresses.map { android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(it).build() }
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(filters, settings, callback)
            withTimeoutOrNull(timeoutMs) { allSeen.await() }
        } catch (e: SecurityException) {
            Log.w("BackpackBLE", "My-panels scan denied by missing Bluetooth permission", e)
            addBleLog("My-panels scan denied: missing permission")
            return emptyList()
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
        val found = seen.values.toList()
        found.forEach(::addNearby)
        addBleLog("My panels: ${found.size} of ${addresses.size} advertising")
        return found
    }

    /** Type byte from the panel's info reply; it overrides the advertised hint. */
    fun updateIPixelType(address: String, typeByte: Int) {
        val hint = ipixelScanTypes[address] ?: storedIPixelType(address)
        if (hint != null && hint != typeByte) {
            val message = "iPixel type: scan 0x%02X, info 0x%02X".format(hint, typeByte)
            Log.w("BackpackBLE", message)
            addBleLog(message)
        }
        ipixelScanTypes[address] = typeByte
        connectionPreferences.edit().putInt("ipixel_type_$address", typeByte).apply()
        refreshMyPanels()
        _nearbyPanels.value = _nearbyPanels.value.map { if (it.address == address) it.copy(spec = ipixelSpec(typeByte)) else it }
        if (currentFamily == PanelFamily.IPixel && gatt?.device?.address == address &&
            gattMachine.phase == GattRetryPolicy.Phase.READY
        ) {
            setConnectedPanel(ipixelSpec(typeByte))
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        if (!hasPermissions()) return
        // A manual connect starts a fresh retry budget and drops any pending automatic retry
        gattMachine.beginManualConnect()
        openGatt(device, retry = null)
    }

    @SuppressLint("MissingPermission")
    private fun openGatt(device: BluetoothDevice, retry: GattRetryPolicy.Retry?) {
        stopScan()

        pendingCommand.disconnect()
        pendingWrite?.second?.complete(BluetoothGatt.GATT_FAILURE)
        pendingWrite = null
        // Close any existing GATT connection before opening a new one
        gatt = null
        gattMachine.disconnect()

        _connectedPanel.value = null
        val displayName = try {
            device.name ?: connectionPreferences.getString("name_${device.address}", null)
        } catch (e: SecurityException) {
            connectionPreferences.getString("name_${device.address}", null)
        }
        _deviceName.value = displayName
        _authCompleted = false
        // TRANSPORT_LE forces BLE transport and avoids status=62 stale-cache errors
        val newGatt = try {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.w("BackpackBLE", "connectGatt denied by missing Bluetooth permission", e)
            _connectionStatus.value = "Missing Permissions"
            return
        }
        if (newGatt == null) {
            _connectionStatus.value = "Disconnected"
            return
        }
        val session = AndroidGattSession(newGatt, device.address, displayName)
        sessions[newGatt] = session
        gatt = newGatt
        gattMachine.attach(session, retry)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopCapabilityScan()
        gatt = null
        _connectedPanel.value = null
        _authCompleted = false
        pendingCommand.disconnect()
        pendingWrite?.second?.complete(BluetoothGatt.GATT_FAILURE)
        pendingWrite = null
        // A user disconnect always wins over a pending automatic retry
        gattMachine.disconnect()
    }

    companion object {
        private const val CAPABILITY_SCAN_MS = 3000L
        private const val DISCOVERY_SCAN_MS = 8000L
        private const val MY_PANELS_SCAN_MS = 5000L
        val SERVICE_UUID: java.util.UUID = GattConnectionMachine.BACKPACK_SERVICE_UUID
        val CHAR_CTRL_UUID: java.util.UUID = GattConnectionMachine.BACKPACK_CTRL_UUID
        val CHAR_DATA_UUID: java.util.UUID = GattConnectionMachine.BACKPACK_DATA_UUID
        val NOTIFY_UUID: java.util.UUID = GattConnectionMachine.BACKPACK_NOTIFY_UUID

        // Security/Auth service AE00
        val SERVICE_AUTH_UUID: java.util.UUID = GattConnectionMachine.AUTH_SERVICE_UUID
        val CHAR_AUTH_WRITE_UUID: java.util.UUID = GattConnectionMachine.AUTH_WRITE_UUID
        val CHAR_AUTH_NOTIFY_UUID: java.util.UUID = GattConnectionMachine.AUTH_NOTIFY_UUID
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val session = sessions[gatt] ?: return
            Log.d("BackpackBLE", "Connection State Change: status=$status newState=$newState")
            gattMachine.onConnectionStateChange(session, status, newState)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val session = sessions[gatt] ?: return
            Log.d("BackpackBLE", "onServicesDiscovered status=$status")
            gattMachine.onServicesDiscovered(session, status)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val session = sessions[gatt] ?: return
            gattMachine.onCharacteristicChanged(session, characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val session = sessions[gatt] ?: return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            gattMachine.onCharacteristicChanged(session, characteristic.uuid, value)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            val session = sessions[gatt] ?: return
            Log.d("BackpackBLE", "onDescriptorWrite: char=${descriptor.characteristic.uuid.toString().substring(4, 8)} status=$status")
            gattMachine.onDescriptorWrite(session, descriptor.characteristic.uuid, status)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val session = sessions[gatt] ?: return
            Log.d("BackpackBLE", "onMtuChanged: mtu=$mtu status=$status")
            gattMachine.onMtuChanged(session, mtu, status)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val session = sessions[gatt] ?: return
            gattMachine.onCharacteristicWrite(session, characteristic.uuid, status)
        }
    } // Close gattCallback

    private class AndroidGattSession(
        val gatt: BluetoothGatt,
        override val address: String,
        override val name: String?
    ) : GattSession {
        override fun hasService(uuid: java.util.UUID): Boolean = gatt.getService(uuid) != null

        override fun hasCharacteristic(serviceUuid: java.util.UUID, charUuid: java.util.UUID): Boolean =
            gatt.getService(serviceUuid)?.getCharacteristic(charUuid) != null

        @SuppressLint("MissingPermission")
        override fun discoverServices(): Boolean = try {
            gatt.discoverServices()
        } catch (e: SecurityException) {
            Log.w("BackpackBLE", "discoverServices denied by missing Bluetooth permission", e)
            false
        }

        @SuppressLint("MissingPermission")
        override fun enableNotification(serviceUuid: java.util.UUID, charUuid: java.util.UUID): Boolean {
            val service = gatt.getService(serviceUuid) ?: return false
            val notifyChar = service.getCharacteristic(charUuid)
            if (notifyChar == null) {
                Log.w("BackpackBLE", "Characteristic $charUuid missing")
                return false
            }
            val descriptor = notifyChar.getDescriptor(GattConnectionMachine.CCCD_UUID)
            if (descriptor == null) {
                Log.w("BackpackBLE", "CCCD missing on $charUuid")
                return false
            }
            return try {
                gatt.setCharacteristicNotification(notifyChar, true)
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
                if (started) Log.d("BackpackBLE", "Enabling notifications on $charUuid")
                started
            } catch (e: SecurityException) {
                Log.w("BackpackBLE", "enableNotification denied by missing Bluetooth permission", e)
                false
            }
        }

        override fun prepareIPixelWrite() {
            // FA02 also allows write-without-response; uploads were verified with responses
            gatt.getService(IPixelProtocol.SERVICE_UUID)
                ?.getCharacteristic(IPixelProtocol.WRITE_UUID)
                ?.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        @SuppressLint("MissingPermission")
        override fun requestMtu(mtu: Int): Boolean = try {
            gatt.requestMtu(mtu)
        } catch (e: SecurityException) {
            Log.w("BackpackBLE", "MTU request denied by missing Bluetooth permission", e)
            false
        } catch (e: Exception) {
            Log.w("BackpackBLE", "MTU request failed", e)
            false
        }

        @SuppressLint("MissingPermission")
        override fun close() {
            try {
                gatt.disconnect()
            } catch (e: SecurityException) {
                Log.w("BackpackBLE", "disconnect denied by missing Bluetooth permission", e)
            }
            try {
                gatt.close()
            } catch (e: SecurityException) {
                Log.w("BackpackBLE", "close denied by missing Bluetooth permission", e)
            }
        }
    }

    private fun handleNotification(charUuid: java.util.UUID, value: ByteArray) {
        if (charUuid == NOTIFY_UUID || charUuid == CHAR_AUTH_NOTIFY_UUID) {
            val hex = value.joinToString("") { "%02X".format(it) }
            Log.d("BackpackBLE", "RX←${charUuid.toString().substring(4,8)} [${value.size}B] $hex")
            addBleLog("RX←${charUuid.toString().substring(4,8)} [${value.size}B] $hex")
            _receivedData.tryEmit(value)
            parseAck(value, charUuid)
        } else if (charUuid == IPixelProtocol.NOTIFY_UUID) {
            val hex = value.joinToString("") { "%02X".format(it) }
            Log.d("BackpackBLE", "RX←fa03 [${value.size}B] $hex")
            addBleLog("RX←fa03 [${value.size}B] $hex")
            _ipixelNotifications.tryEmit(value.copyOf())
        }
    }
    
    private fun parseAck(data: ByteArray, sourceChar: java.util.UUID) {
        // Auth characteristic (AE02) — store full payload for auth handshake
        if (sourceChar == CHAR_AUTH_NOTIFY_UUID) {
             val copy = data.copyOf()
             _lastAuthResponse.value = copy
             _authResponses.tryEmit(copy)
             val hex = data.joinToString("") { "%02X".format(it) }
             Log.d("BackpackBLE", "Auth Response [${data.size}B]: $hex")
             return
        }

        if (sourceChar != NOTIFY_UUID || !BackpackFrame.isValidNotification(data)) return
        BackpackFrame.parseDataAck(data)?.let { (index, status) ->
            lastAckStatus = status
            _lastAckIndex.value = index
            _ackEvents.tryEmit(index to status)
        }
        // Match only validated A953 responses and the requested opcode. Auth/data/ready
        // events cannot acknowledge an unrelated settings command.
        pendingCommand.acceptA953Notification(data)
    }

    /** One control transaction, returning its validated A953 response or null. */
    suspend fun sendCommand(
        frame: ByteArray,
        timeoutMs: Long = 2000L,
        charUuid: java.util.UUID = CHAR_CTRL_UUID
    ): ByteArray? = commandMutex.withLock {
        require(BackpackFrame.isValid(frame)) { "Invalid command frame" }
        val response = pendingCommand.register(frame[1].toInt() and 0xFF)
        try {
            if (!writeDataSuspend(frame, charUuid)) return@withLock null
            withTimeoutOrNull(timeoutMs) { response.await() }
        } finally {
            pendingCommand.clear(response)
        }
    }

    private val _receivedData = kotlinx.coroutines.flow.MutableSharedFlow<ByteArray>(extraBufferCapacity = 10)
    val receivedData = _receivedData.asSharedFlow() // Expose as SharedFlow

    @SuppressLint("MissingPermission")
    fun writeData(data: ByteArray, charUuid: java.util.UUID = CHAR_DATA_UUID, serviceUuid: java.util.UUID = SERVICE_UUID): Boolean {
        if (gatt == null) {
            Log.e("BackpackBLE", "Gatt is null - cannot write")
            return false
        }
        val service = gatt?.getService(serviceUuid)
        val characteristic = service?.getCharacteristic(charUuid)

        if (characteristic != null) {
            // Use the characteristic's native default writeType (set by Android from GATT properties)
            // Do NOT override — manufacturer app (iledcolor) also uses the default
            val nativeWriteType = characteristic.writeType
            Log.d("BackpackBLE", "writeData to ${charUuid.toString().substring(4, 8)} nativeType=${if (nativeWriteType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) "NO_RESP" else "DEFAULT"} props=${characteristic.properties}")

            val status = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt?.writeCharacteristic(characteristic, data, nativeWriteType) ?: 1
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = data
                    @Suppress("DEPRECATION")
                    if (gatt?.writeCharacteristic(characteristic) == true) 0 else 1
                }
            } catch (e: SecurityException) {
                Log.w("BackpackBLE", "writeData denied by missing Bluetooth permission", e)
                1
            }

            if (status != 0) {
                Log.e("BackpackBLE", "Write ERROR to ${charUuid.toString().substring(4, 8)} size: ${data.size} code: $status")
            } else {
                Log.d("BackpackBLE", "Write OK to ${charUuid.toString().substring(4, 8)} size: ${data.size}")
            }
            return status == 0
        } else {
            Log.e("BackpackBLE", "Characteristic $charUuid not found in service $serviceUuid")
            return false
        }
    }

    /**
     * Suspend version of writeData that waits for onCharacteristicWrite callback.
     * Uses the characteristic's NATIVE default writeType (set by Android from GATT properties).
     * This matches iledcolor manufacturer app behavior — it never overrides writeType.
     *
     * Android sets default writeType based on properties:
     * - PROPERTY_WRITE_NO_RESPONSE (0x04) → WRITE_TYPE_NO_RESPONSE
     * - PROPERTY_WRITE (0x08) → WRITE_TYPE_DEFAULT
     * If both are present, Android defaults to NO_RESPONSE.
     */
    @SuppressLint("MissingPermission")
    suspend fun writeDataSuspend(
        data: ByteArray,
        charUuid: java.util.UUID = CHAR_DATA_UUID,
        serviceUuid: java.util.UUID = SERVICE_UUID,
        logWrite: Boolean = true
    ): Boolean {
        val writingGatt = gatt
        if (writingGatt == null) {
            Log.e("BackpackBLE", "Gatt is null - cannot write")
            return false
        }
        val service = writingGatt.getService(serviceUuid)
        val characteristic = service?.getCharacteristic(charUuid)

        if (characteristic == null) {
            Log.e("BackpackBLE", "Characteristic $charUuid not found in service $serviceUuid")
            return false
        }

        val props = characteristic.properties
        val hasWrite = (props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        val hasNoResponse = (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0

        if (!hasWrite && !hasNoResponse) {
            Log.e("BackpackBLE", "Char ${charUuid.toString().substring(4,8)} has no writable property! props=$props")
            return false
        }

        // Use the characteristic's native default writeType — do NOT override
        // This matches manufacturer app (iledcolor) behavior
        val writeType = characteristic.writeType
        val isNoResponse = writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

        val hexPreview = data.take(32).joinToString("") { "%02X".format(it) } + if (data.size > 32) "..." else ""
        Log.d("BackpackBLE", "TX→${charUuid.toString().substring(4,8)} [${data.size}B] $hexPreview")
        if (logWrite) addBleLog("TX→${charUuid.toString().substring(4,8)} [${data.size}B] $hexPreview")

        // Serialize: Android BLE allows only ONE outstanding GATT operation. The mutex
        // also prevents two coroutines (e.g. upload + auth) from overwriting each other's
        // pending deferred — previously the callback could complete the wrong write.
        return writeMutex.withLock {
            // A queued write must never send an old connection's characteristic to a new GATT.
            if (gatt !== writingGatt) return@withLock false
            val deferred = CompletableDeferred<Int>()
            pendingWrite = charUuid to deferred

            val enqueueOk = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    writingGatt.writeCharacteristic(characteristic, data, writeType) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = data
                    @Suppress("DEPRECATION")
                    writingGatt.writeCharacteristic(characteristic)
                }
            } catch (e: SecurityException) {
                Log.w("BackpackBLE", "Write denied by missing Bluetooth permission", e)
                false
            }

            if (!enqueueOk) {
                Log.e("BackpackBLE", "Write ENQUEUE FAILED to ${charUuid.toString().substring(4,8)} size: ${data.size}")
                pendingWrite = null
                return@withLock false
            }

            // Wait for callback. For NO_RESPONSE, use shorter timeout + fallback.
            val timeoutMs = if (isNoResponse) 500L else 2000L
            val result = try {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } finally {
                pendingWrite = null
            }

            if (result == null) {
                if (isNoResponse) {
                    // NO_RESPONSE callback might not fire on all Android versions — treat as success
                    Log.d("BackpackBLE", "Write NO_RESP timeout (expected on some devices) to ${charUuid.toString().substring(4,8)} size: ${data.size}")
                    return@withLock true
                }
                Log.e("BackpackBLE", "Write TIMEOUT to ${charUuid.toString().substring(4,8)} size: ${data.size}")
                return@withLock false
            }
            if (result != BluetoothGatt.GATT_SUCCESS) {
                Log.e("BackpackBLE", "Write REJECTED to ${charUuid.toString().substring(4,8)} size: ${data.size} gattStatus: $result")
                return@withLock false
            }
            Log.d("BackpackBLE", "Write CONFIRMED to ${charUuid.toString().substring(4,8)} size: ${data.size}")
            return@withLock true
        }
    }

    /**
     * Writes [data] to FA02 in [IPixelProtocol.pieceSize] pieces (`mtu - 3`, at most 512), each confirmed before the next; false on the first failed piece.
     * The BLE log gets one line per call, not per piece (an upload window is hundreds of pieces at MTU 23).
     */
    suspend fun writeIPixel(data: ByteArray): Boolean {
        val piece = IPixelProtocol.pieceSize(mtu)
        val hexPreview = data.take(32).joinToString("") { "%02X".format(it) } + if (data.size > 32) "..." else ""
        addBleLog("TX→fa02 [${data.size}B in ${(data.size + piece - 1) / piece} pieces] $hexPreview")
        var offset = 0
        while (offset < data.size) {
            val end = minOf(data.size, offset + piece)
            if (!writeDataSuspend(data.copyOfRange(offset, end), IPixelProtocol.WRITE_UUID, IPixelProtocol.SERVICE_UUID, logWrite = false)) return false
            offset = end
        }
        return true
    }

    /**
     * Write to AE01 (auth characteristic) and wait for AE02 response.
     * Returns the response ByteArray, or null on timeout.
     */
    @SuppressLint("MissingPermission")
    suspend fun writeAuthSuspend(data: ByteArray, timeoutMs: Long = 3000L): ByteArray? = coroutineScope {
        // Subscribe BEFORE writing (UNDISPATCHED runs until first suspension = collect),
        // so a fast response can't be missed and a stale one can't satisfy this step
        val responseJob = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(timeoutMs) { _authResponses.first() }
        }

        val writeOk = writeDataSuspend(data, CHAR_AUTH_WRITE_UUID, SERVICE_AUTH_UUID)
        if (!writeOk) {
            Log.e("BackpackBLE", "Auth write to AE01 failed")
            responseJob.cancel()
            return@coroutineScope null
        }

        val response = responseJob.await()
        if (response == null) {
            Log.w("BackpackBLE", "Auth response timeout (${timeoutMs}ms)")
        }
        response
    }

    /** Reset auth response state (call before starting auth handshake). */
    fun resetAuthState() {
        _lastAuthResponse.value = null
    }

    /** Reset data-ACK index (call before each upload so a stale index can't match packet 0). */
    fun resetAckState() {
        _lastAckIndex.value = -1
        lastAckStatus = -1
    }

    /** Mark auth as completed for this connection. */
    fun markAuthCompleted() {
        _authCompleted = true
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice): String? = try {
        device.name
    } catch (_: SecurityException) {
        null
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
                ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        } else {
            if (ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
               return false
            }
        }
        return true
    }
    
}

/** Pure MTU negotiation rules (unit-testable without Android). */
internal object MtuNegotiation {
    const val DEFAULT_MTU = 23
    const val TIMEOUT_MS = 5_000L

    fun effectiveMtu(status: Int, reportedMtu: Int): Int =
        if (status == 0 && reportedMtu >= DEFAULT_MTU) reportedMtu else DEFAULT_MTU

    fun shouldFallBack(phase: GattRetryPolicy.Phase): Boolean =
        phase == GattRetryPolicy.Phase.DISCOVERING

    /** MTU may only change while negotiating; after READY the chunk size must stay stable. */
    fun shouldAcceptMtuChange(phase: GattRetryPolicy.Phase): Boolean =
        phase == GattRetryPolicy.Phase.DISCOVERING
}
