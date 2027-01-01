package com.batoh.core.data.bluetooth

import com.batoh.core.data.bluetooth.ipixel.IPixelProtocol
import java.util.UUID

/**
 * Minimal Android-free seam over a single active GATT client connection so the setup,
 * MTU fallback, retry and disconnect state machine can be unit-tested on the JVM.
 */
internal interface GattSession {
    val address: String
    val name: String?
    fun hasService(uuid: UUID): Boolean
    fun hasCharacteristic(serviceUuid: UUID, charUuid: UUID): Boolean
    fun discoverServices(): Boolean
    fun enableNotification(serviceUuid: UUID, charUuid: UUID): Boolean
    fun prepareIPixelWrite()
    fun requestMtu(mtu: Int): Boolean
    fun close()
}

/**
 * Handles the GATT lifecycle callbacks for both backpack (A950/AE00) and iPixel (00FA) panels:
 * CCCD chaining, MTU request + watchdog fallback, bounded early retry (133/62), and cleanup on
 * disconnect. Pure Kotlin with an injected scheduler so JVM tests run deterministically.
 */
internal class GattConnectionMachine(
    private val retryPolicy: GattRetryPolicy = GattRetryPolicy(),
    private val hasConnectPermission: () -> Boolean,
    private val isOperationInFlight: () -> Boolean,
    private val schedule: (delayMs: Long, action: () -> Unit) -> () -> Unit,
    private val listener: Listener
) {
    interface Listener {
        fun onStatusChanged(status: String)
        fun onLog(message: String)
        fun onFamilyDiscovered(session: GattSession, family: PanelFamily)
        fun onServicesReady(session: GattSession)
        fun onReady(session: GattSession, family: PanelFamily?, mtu: Int)
        fun onDisconnectedCleanup(session: GattSession)
        fun onRetry(session: GattSession, retry: GattRetryPolicy.Retry)
        fun onNotification(charUuid: UUID, value: ByteArray)
        fun onCharacteristicWrite(charUuid: UUID, status: Int)
    }

    @Volatile var currentSession: GattSession? = null
        private set
    @Volatile var phase: GattRetryPolicy.Phase = GattRetryPolicy.Phase.IDLE
        private set
    @Volatile var connectedFamily: PanelFamily? = null
        private set
    @Volatile var mtu: Int = MtuNegotiation.DEFAULT_MTU
        private set

    @Volatile private var cancelMtuWatchdog: (() -> Unit)? = null
    @Volatile private var cancelPendingRetry: (() -> Unit)? = null

    /** Resets retry budget for a user-initiated connect. */
    fun beginManualConnect() {
        retryPolicy.reset()
        cancelRetry()
    }

    /** Replaces any active session with [session] and enters [GattRetryPolicy.Phase.CONNECTING]. */
    fun attach(session: GattSession, retry: GattRetryPolicy.Retry?) {
        val previous = currentSession
        currentSession = null
        previous?.close()

        stopMtuWatchdog()
        phase = GattRetryPolicy.Phase.CONNECTING
        connectedFamily = null
        mtu = MtuNegotiation.DEFAULT_MTU
        currentSession = session

        // Status must keep the "Connecting" prefix: UI and transfer manager match on it.
        listener.onStatusChanged(
            if (retry != null) "Connecting (retry ${retry.attempt}/${retry.maxRetries})..."
            else "Connecting to ${session.name ?: "Unknown"}..."
        )
    }

    /** User-initiated disconnect: always cancels any pending automatic retry. */
    fun disconnect(): GattSession? {
        retryPolicy.cancel()
        cancelRetry()
        stopMtuWatchdog()
        phase = GattRetryPolicy.Phase.IDLE
        connectedFamily = null
        mtu = MtuNegotiation.DEFAULT_MTU
        val previous = currentSession
        currentSession = null
        previous?.close()
        listener.onStatusChanged("Disconnected")
        return previous
    }

    fun onConnectionStateChange(session: GattSession, status: Int, newState: Int) {
        if (currentSession !== session) return
        when (newState) {
            STATE_CONNECTED -> {
                phase = GattRetryPolicy.Phase.DISCOVERING
                listener.onStatusChanged("Connected! Discovering services...")
                if (!session.discoverServices()) {
                    listener.onLog("Service discovery could not be started")
                    listener.onStatusChanged("Service Discovery Failed")
                }
            }
            STATE_DISCONNECTED -> {
                val previousPhase = phase
                stopMtuWatchdog()
                phase = GattRetryPolicy.Phase.IDLE
                connectedFamily = null
                val retrying = scheduleRetryIfAllowed(session, status, previousPhase)
                if (!retrying) {
                    listener.onStatusChanged("Disconnected")
                }
                session.close()
                if (currentSession === session) currentSession = null
                mtu = MtuNegotiation.DEFAULT_MTU
                listener.onDisconnectedCleanup(session)
            }
            else -> listener.onStatusChanged("Connection state: $newState (Status: $status)")
        }
    }

    fun onServicesDiscovered(session: GattSession, status: Int) {
        if (currentSession !== session) return
        if (status != GATT_SUCCESS) {
            listener.onStatusChanged("Service Discovery Failed: $status")
            return
        }
        when {
            session.hasService(BACKPACK_SERVICE_UUID) -> {
                connectedFamily = PanelFamily.Backpack
                listener.onFamilyDiscovered(session, PanelFamily.Backpack)
                if (session.hasCharacteristic(BACKPACK_SERVICE_UUID, BACKPACK_CTRL_UUID) &&
                    session.hasCharacteristic(BACKPACK_SERVICE_UUID, BACKPACK_DATA_UUID)
                ) {
                    armMtuWatchdog(session)
                    if (!session.enableNotification(BACKPACK_SERVICE_UUID, BACKPACK_NOTIFY_UUID)) {
                        continueWithDefaultMtu(session, "notification setup failed")
                    }
                } else {
                    listener.onStatusChanged("Target Characteristics Not Found")
                }
            }
            session.hasService(IPixelProtocol.SERVICE_UUID) -> {
                connectedFamily = PanelFamily.IPixel
                listener.onFamilyDiscovered(session, PanelFamily.IPixel)
                session.prepareIPixelWrite()
                armMtuWatchdog(session)
                if (!session.enableNotification(IPixelProtocol.SERVICE_UUID, IPixelProtocol.NOTIFY_UUID)) {
                    continueWithDefaultMtu(session, "notification setup failed")
                }
            }
            else -> listener.onStatusChanged("Target Service Not Found")
        }
        listener.onServicesReady(session)
    }

    fun onDescriptorWrite(session: GattSession, charUuid: UUID, status: Int) {
        if (currentSession !== session) return
        if (status != GATT_SUCCESS) {
            listener.onStatusChanged("Failed to enable notifications: $status")
            continueWithDefaultMtu(session, "descriptor write failed ($status)")
            return
        }
        when (charUuid) {
            BACKPACK_NOTIFY_UUID -> {
                // Manufacturer sequence: enable A953, then AE02 if present, then request MTU 512.
                if (session.hasService(AUTH_SERVICE_UUID)) {
                    if (!session.enableNotification(AUTH_SERVICE_UUID, AUTH_NOTIFY_UUID)) {
                        continueWithDefaultMtu(session, "auth notification setup failed")
                    }
                } else {
                    requestMtuIfPermitted(session)
                }
            }
            AUTH_NOTIFY_UUID, IPixelProtocol.NOTIFY_UUID -> requestMtuIfPermitted(session)
        }
    }

    fun onMtuChanged(session: GattSession, reportedMtu: Int, status: Int) {
        if (currentSession !== session) return
        // Ignore a late callback after the watchdog already moved us to READY so chunk size stays stable.
        if (!MtuNegotiation.shouldAcceptMtuChange(phase)) {
            listener.onLog("Ignoring late onMtuChanged mtu=$reportedMtu (phase=$phase)")
            return
        }
        stopMtuWatchdog()
        phase = GattRetryPolicy.Phase.READY
        mtu = MtuNegotiation.effectiveMtu(status, reportedMtu)
        listener.onStatusChanged(
            if (status == GATT_SUCCESS) "Ready (MTU=$mtu)"
            else "Ready (MTU negotiation failed, using default)"
        )
        listener.onReady(session, connectedFamily, mtu)
    }

    fun onCharacteristicChanged(session: GattSession, charUuid: UUID, value: ByteArray) {
        if (currentSession !== session) return
        listener.onNotification(charUuid, value)
    }

    fun onCharacteristicWrite(session: GattSession, charUuid: UUID, status: Int) {
        if (currentSession !== session) return
        listener.onCharacteristicWrite(charUuid, status)
    }

    private fun requestMtuIfPermitted(session: GattSession) {
        if (!hasConnectPermission()) {
            continueWithDefaultMtu(session, "missing permission")
            return
        }
        if (!session.requestMtu(TARGET_MTU)) {
            continueWithDefaultMtu(session, "requestMtu not started")
            return
        }
        armMtuWatchdog(session)
    }

    private fun armMtuWatchdog(session: GattSession) {
        stopMtuWatchdog()
        cancelMtuWatchdog = schedule(MtuNegotiation.TIMEOUT_MS) {
            continueWithDefaultMtu(session, "MTU negotiation timeout")
        }
    }

    private fun stopMtuWatchdog() {
        cancelMtuWatchdog?.invoke()
        cancelMtuWatchdog = null
    }

    private fun cancelRetry() {
        cancelPendingRetry?.invoke()
        cancelPendingRetry = null
    }

    private fun continueWithDefaultMtu(session: GattSession, reason: String) {
        if (currentSession !== session || !MtuNegotiation.shouldFallBack(phase)) return
        stopMtuWatchdog()
        listener.onLog("Continuing with default MTU: $reason")
        mtu = MtuNegotiation.DEFAULT_MTU
        phase = GattRetryPolicy.Phase.READY
        listener.onStatusChanged("Ready (MTU negotiation failed, using default)")
        listener.onReady(session, connectedFamily, mtu)
    }

    private fun scheduleRetryIfAllowed(
        session: GattSession,
        status: Int,
        previousPhase: GattRetryPolicy.Phase
    ): Boolean {
        val retry = retryPolicy.onDisconnected(status, previousPhase, operationInFlight = isOperationInFlight())
            ?: return false
        val message = "GATT status=$status during ${previousPhase.name.lowercase()} — retry ${retry.attempt}/${retry.maxRetries} in ${retry.delayMs} ms"
        listener.onLog(message)
        listener.onStatusChanged("Connecting (retry ${retry.attempt}/${retry.maxRetries})...")
        cancelRetry()
        cancelPendingRetry = schedule(retry.delayMs) {
            if (!retryPolicy.isCurrent(retry.token) || currentSession != null) return@schedule
            cancelPendingRetry = null
            if (!hasConnectPermission()) {
                listener.onStatusChanged("Disconnected")
                return@schedule
            }
            listener.onRetry(session, retry)
        }
        return true
    }

    companion object {
        const val STATE_DISCONNECTED = 0
        const val STATE_CONNECTED = 2
        const val GATT_SUCCESS = 0
        const val GATT_FAILURE = 257
        const val TARGET_MTU = 512

        val BACKPACK_SERVICE_UUID: UUID = UUID.fromString("0000a950-0000-1000-8000-00805f9b34fb")
        val BACKPACK_CTRL_UUID: UUID = UUID.fromString("0000a951-0000-1000-8000-00805f9b34fb")
        val BACKPACK_DATA_UUID: UUID = UUID.fromString("0000a952-0000-1000-8000-00805f9b34fb")
        val BACKPACK_NOTIFY_UUID: UUID = UUID.fromString("0000a953-0000-1000-8000-00805f9b34fb")

        val AUTH_SERVICE_UUID: UUID = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb")
        val AUTH_WRITE_UUID: UUID = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb")
        val AUTH_NOTIFY_UUID: UUID = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb")

        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
