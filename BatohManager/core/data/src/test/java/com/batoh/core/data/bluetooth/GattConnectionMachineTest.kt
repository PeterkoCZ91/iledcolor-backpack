package com.batoh.core.data.bluetooth

import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.AUTH_NOTIFY_UUID
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.AUTH_SERVICE_UUID
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.BACKPACK_CTRL_UUID
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.BACKPACK_DATA_UUID
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.BACKPACK_NOTIFY_UUID
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.BACKPACK_SERVICE_UUID
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.GATT_FAILURE
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.GATT_SUCCESS
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.STATE_CONNECTED
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.STATE_DISCONNECTED
import com.batoh.core.data.bluetooth.GattConnectionMachine.Companion.TARGET_MTU
import com.batoh.core.data.bluetooth.ipixel.IPixelProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class GattConnectionMachineTest {

    private class FakeSession(
        override val address: String = "00:00:00:00:00:01",
        override val name: String? = "TestPanel",
        private val services: Map<UUID, Set<UUID>> = mapOf(
            BACKPACK_SERVICE_UUID to setOf(BACKPACK_CTRL_UUID, BACKPACK_DATA_UUID, BACKPACK_NOTIFY_UUID),
            AUTH_SERVICE_UUID to setOf(AUTH_NOTIFY_UUID)
        )
    ) : GattSession {
        val events = mutableListOf<String>()
        var discoverServicesResult = true
        var enableNotificationResult: (UUID, UUID) -> Boolean = { _, _ -> true }
        var requestMtuResult = true
        var closed = false

        override fun hasService(uuid: UUID): Boolean = uuid in services
        override fun hasCharacteristic(serviceUuid: UUID, charUuid: UUID): Boolean =
            services[serviceUuid]?.contains(charUuid) == true

        override fun discoverServices(): Boolean {
            events += "discoverServices"
            return discoverServicesResult
        }

        override fun enableNotification(serviceUuid: UUID, charUuid: UUID): Boolean {
            events += "enable:$charUuid"
            return enableNotificationResult(serviceUuid, charUuid)
        }

        override fun prepareIPixelWrite() {
            events += "prepareIPixelWrite"
        }

        override fun requestMtu(mtu: Int): Boolean {
            events += "requestMtu:$mtu"
            return requestMtuResult
        }

        override fun close() {
            closed = true
            events += "close"
        }
    }

    private class ScheduledTask(val delayMs: Long, val action: () -> Unit, var cancelled: Boolean = false)

    private class Harness(
        var connectPermission: Boolean = true,
        var operationInFlight: Boolean = false
    ) {
        val scheduled = mutableListOf<ScheduledTask>()
        val statuses = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val families = mutableListOf<PanelFamily>()
        val readyEvents = mutableListOf<Triple<String, PanelFamily?, Int>>()
        val cleanups = mutableListOf<String>()
        val retries = mutableListOf<GattRetryPolicy.Retry>()
        val notifications = mutableListOf<Pair<UUID, ByteArray>>()
        val writes = mutableListOf<Pair<UUID, Int>>()

        val machine = GattConnectionMachine(
            retryPolicy = GattRetryPolicy(),
            hasConnectPermission = { connectPermission },
            isOperationInFlight = { operationInFlight },
            schedule = { delayMs, action ->
                val task = ScheduledTask(delayMs, action)
                scheduled += task
                { task.cancelled = true }
            },
            listener = object : GattConnectionMachine.Listener {
                override fun onStatusChanged(status: String) { statuses += status }
                override fun onLog(message: String) { logs += message }
                override fun onFamilyDiscovered(session: GattSession, family: PanelFamily) { families += family }
                override fun onServicesReady(session: GattSession) {}
                override fun onReady(session: GattSession, family: PanelFamily?, mtu: Int) {
                    readyEvents += Triple(session.address, family, mtu)
                }
                override fun onDisconnectedCleanup(session: GattSession) { cleanups += session.address }
                override fun onRetry(session: GattSession, retry: GattRetryPolicy.Retry) { retries += retry }
                override fun onNotification(charUuid: UUID, value: ByteArray) { notifications += charUuid to value }
                override fun onCharacteristicWrite(charUuid: UUID, status: Int) { writes += charUuid to status }
            }
        )

        fun fireNextTask(delayMs: Long? = null) {
            val task = scheduled.firstOrNull { !it.cancelled && (delayMs == null || it.delayMs == delayMs) }
                ?: error("No active scheduled task (delayMs=$delayMs)")
            task.cancelled = true
            task.action()
        }

        fun hasActiveTask(delayMs: Long): Boolean = scheduled.any { !it.cancelled && it.delayMs == delayMs }
    }

    @Test
    fun backpackChainsA953ThenAe02ThenMtu512() {
        val h = Harness()
        val session = FakeSession()
        h.machine.beginManualConnect()
        h.machine.attach(session, retry = null)
        assertEquals(GattRetryPolicy.Phase.CONNECTING, h.machine.phase)

        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        assertEquals(GattRetryPolicy.Phase.DISCOVERING, h.machine.phase)

        h.machine.onServicesDiscovered(session, GATT_SUCCESS)
        assertEquals(PanelFamily.Backpack, h.machine.connectedFamily)
        assertEquals(listOf("discoverServices", "enable:$BACKPACK_NOTIFY_UUID"), session.events)
        assertTrue(h.hasActiveTask(MtuNegotiation.TIMEOUT_MS))

        h.machine.onDescriptorWrite(session, BACKPACK_NOTIFY_UUID, GATT_SUCCESS)
        assertEquals("enable:$AUTH_NOTIFY_UUID", session.events.last())

        h.machine.onDescriptorWrite(session, AUTH_NOTIFY_UUID, GATT_SUCCESS)
        assertEquals("requestMtu:$TARGET_MTU", session.events.last())

        h.machine.onMtuChanged(session, 512, GATT_SUCCESS)
        assertEquals(GattRetryPolicy.Phase.READY, h.machine.phase)
        assertEquals(512, h.machine.mtu)
        assertFalse(h.hasActiveTask(MtuNegotiation.TIMEOUT_MS))
        assertEquals("Ready (MTU=512)", h.statuses.last())
        assertEquals(listOf(Triple(session.address, PanelFamily.Backpack, 512)), h.readyEvents)
    }

    @Test
    fun backpackWithoutAuthServiceRequestsMtuRightAfterA953() {
        val h = Harness()
        val session = FakeSession(
            services = mapOf(
                BACKPACK_SERVICE_UUID to setOf(BACKPACK_CTRL_UUID, BACKPACK_DATA_UUID, BACKPACK_NOTIFY_UUID)
            )
        )
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(session, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, BACKPACK_NOTIFY_UUID, GATT_SUCCESS)

        assertEquals(
            listOf("discoverServices", "enable:$BACKPACK_NOTIFY_UUID", "requestMtu:$TARGET_MTU"),
            session.events
        )
    }

    @Test
    fun ipixelPreparesWriteEnablesFa03ThenRequestsMtu() {
        val h = Harness()
        val session = FakeSession(
            services = mapOf(
                IPixelProtocol.SERVICE_UUID to setOf(IPixelProtocol.WRITE_UUID, IPixelProtocol.NOTIFY_UUID)
            )
        )
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(session, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, IPixelProtocol.NOTIFY_UUID, GATT_SUCCESS)
        h.machine.onMtuChanged(session, 247, GATT_SUCCESS)

        assertEquals(
            listOf("discoverServices", "prepareIPixelWrite", "enable:${IPixelProtocol.NOTIFY_UUID}", "requestMtu:$TARGET_MTU"),
            session.events
        )
        assertEquals(PanelFamily.IPixel, h.machine.connectedFamily)
        assertEquals(247, h.machine.mtu)
        assertEquals(GattRetryPolicy.Phase.READY, h.machine.phase)
    }

    @Test
    fun mtuWatchdogFallsBackToDefaultAndIgnoresLateMtuChange() {
        val h = Harness()
        val session = FakeSession()
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(session, GATT_SUCCESS)

        h.fireNextTask(MtuNegotiation.TIMEOUT_MS)
        assertEquals(GattRetryPolicy.Phase.READY, h.machine.phase)
        assertEquals(MtuNegotiation.DEFAULT_MTU, h.machine.mtu)
        assertEquals(1, h.readyEvents.size)

        h.machine.onMtuChanged(session, 512, GATT_SUCCESS)
        assertEquals(MtuNegotiation.DEFAULT_MTU, h.machine.mtu)
        assertEquals(1, h.readyEvents.size)
        assertTrue(h.logs.any { it.contains("Ignoring late onMtuChanged") })
    }

    @Test
    fun failedDescriptorWriteFallsBackToDefaultMtu() {
        val h = Harness()
        val session = FakeSession()
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(session, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, BACKPACK_NOTIFY_UUID, GATT_FAILURE)

        assertEquals(GattRetryPolicy.Phase.READY, h.machine.phase)
        assertEquals(MtuNegotiation.DEFAULT_MTU, h.machine.mtu)
        assertEquals(1, h.readyEvents.size)
    }

    @Test
    fun missingConnectPermissionSkipsMtuRequestAndFallsBack() {
        val h = Harness(connectPermission = false)
        val session = FakeSession()
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(session, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, BACKPACK_NOTIFY_UUID, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, AUTH_NOTIFY_UUID, GATT_SUCCESS)

        assertFalse(session.events.any { it.startsWith("requestMtu:") })
        assertEquals(GattRetryPolicy.Phase.READY, h.machine.phase)
        assertEquals(MtuNegotiation.DEFAULT_MTU, h.machine.mtu)
    }

    @Test
    fun requestMtuFailureFallsBackToDefaultMtu() {
        val h = Harness()
        val session = FakeSession().apply { requestMtuResult = false }
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(session, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, BACKPACK_NOTIFY_UUID, GATT_SUCCESS)
        h.machine.onDescriptorWrite(session, AUTH_NOTIFY_UUID, GATT_SUCCESS)

        assertEquals(GattRetryPolicy.Phase.READY, h.machine.phase)
        assertEquals(MtuNegotiation.DEFAULT_MTU, h.machine.mtu)
    }

    @Test
    fun earlyGatt133SchedulesSingleRetryAndDisconnectCancelsIt() {
        val h = Harness()
        val s1 = FakeSession()
        h.machine.beginManualConnect()
        h.machine.attach(s1, retry = null)
        h.machine.onConnectionStateChange(s1, GattRetryPolicy.STATUS_GATT_ERROR, STATE_DISCONNECTED)

        assertTrue(s1.closed)
        assertNull(h.machine.currentSession)
        assertEquals(listOf(s1.address), h.cleanups)
        assertEquals("Connecting (retry 1/1)...", h.statuses.last())
        assertTrue(h.hasActiveTask(GattRetryPolicy.DEFAULT_RETRY_DELAY_MS))

        h.machine.disconnect()
        assertFalse(h.hasActiveTask(GattRetryPolicy.DEFAULT_RETRY_DELAY_MS))
        assertEquals("Disconnected", h.statuses.last())
        assertTrue(h.retries.isEmpty())
    }

    @Test
    fun retryFiresOnceAndDoesNotRetrySecondFailure() {
        val h = Harness()
        val s1 = FakeSession()
        h.machine.beginManualConnect()
        h.machine.attach(s1, retry = null)
        h.machine.onConnectionStateChange(s1, GattRetryPolicy.STATUS_CONN_FAIL_ESTABLISH, STATE_DISCONNECTED)

        h.fireNextTask(GattRetryPolicy.DEFAULT_RETRY_DELAY_MS)
        assertEquals(1, h.retries.size)

        val s2 = FakeSession()
        h.machine.attach(s2, retry = h.retries.single())
        h.machine.onConnectionStateChange(s2, GattRetryPolicy.STATUS_GATT_ERROR, STATE_DISCONNECTED)
        assertEquals("Disconnected", h.statuses.last())
        assertFalse(h.hasActiveTask(GattRetryPolicy.DEFAULT_RETRY_DELAY_MS))
    }

    @Test
    fun revokedPermissionWhenRetryFiresDisconnectsCleanly() {
        val h = Harness()
        val session = FakeSession()
        h.machine.beginManualConnect()
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GattRetryPolicy.STATUS_GATT_ERROR, STATE_DISCONNECTED)

        h.connectPermission = false
        h.fireNextTask(GattRetryPolicy.DEFAULT_RETRY_DELAY_MS)

        assertTrue(h.retries.isEmpty())
        assertEquals("Disconnected", h.statuses.last())
    }

    @Test
    fun disconnectDuringReadyOrWithOperationInFlightNeverRetries() {
        val h = Harness()
        val s1 = FakeSession()
        h.machine.beginManualConnect()
        h.machine.attach(s1, retry = null)
        h.machine.onConnectionStateChange(s1, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(s1, GATT_SUCCESS)
        h.machine.onMtuChanged(s1, 512, GATT_SUCCESS)
        h.machine.onConnectionStateChange(s1, GattRetryPolicy.STATUS_GATT_ERROR, STATE_DISCONNECTED)

        assertTrue(h.retries.isEmpty())
        assertEquals("Disconnected", h.statuses.last())
        assertEquals(listOf(s1.address), h.cleanups)
        assertEquals(MtuNegotiation.DEFAULT_MTU, h.machine.mtu)
        assertNull(h.machine.connectedFamily)

        h.operationInFlight = true
        val s2 = FakeSession(address = "00:00:00:00:00:02")
        h.machine.beginManualConnect()
        h.machine.attach(s2, retry = null)
        h.machine.onConnectionStateChange(s2, GattRetryPolicy.STATUS_GATT_ERROR, STATE_DISCONNECTED)
        assertTrue(h.retries.isEmpty())
        assertEquals("Disconnected", h.statuses.last())
        assertEquals(listOf(s1.address, s2.address), h.cleanups)
    }

    @Test
    fun discoverServicesFailureReportsErrorWithoutCrashing() {
        val h = Harness()
        val session = FakeSession().apply { discoverServicesResult = false }
        h.machine.attach(session, retry = null)
        h.machine.onConnectionStateChange(session, GATT_SUCCESS, STATE_CONNECTED)

        assertEquals("Service Discovery Failed", h.statuses.last())
    }

    @Test
    fun staleCallbacksFromPreviousSessionAreIgnored() {
        val h = Harness()
        val s1 = FakeSession(address = "00:00:00:00:00:01")
        val s2 = FakeSession(address = "00:00:00:00:00:02")
        h.machine.attach(s1, retry = null)
        h.machine.attach(s2, retry = null)
        assertTrue(s1.closed)

        h.machine.onConnectionStateChange(s1, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onCharacteristicChanged(s1, BACKPACK_NOTIFY_UUID, byteArrayOf(0x54))
        h.machine.onCharacteristicWrite(s1, BACKPACK_DATA_UUID, GATT_SUCCESS)
        assertEquals(GattRetryPolicy.Phase.CONNECTING, h.machine.phase)
        assertTrue(h.notifications.isEmpty())
        assertTrue(h.writes.isEmpty())

        val payload = byteArrayOf(0x54, 0x01)
        h.machine.onCharacteristicChanged(s2, BACKPACK_NOTIFY_UUID, payload)
        h.machine.onCharacteristicWrite(s2, BACKPACK_DATA_UUID, GATT_SUCCESS)
        assertEquals(1, h.notifications.size)
        assertEquals(BACKPACK_NOTIFY_UUID, h.notifications.single().first)
        assertArrayEquals(payload, h.notifications.single().second)
        assertEquals(listOf(BACKPACK_DATA_UUID to GATT_SUCCESS), h.writes)
    }

    @Test
    fun unknownServiceAndMissingCharacteristicsDoNotEnterReady() {
        val h = Harness()
        val unknown = FakeSession(services = emptyMap())
        h.machine.attach(unknown, retry = null)
        h.machine.onConnectionStateChange(unknown, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(unknown, GATT_SUCCESS)
        assertEquals("Target Service Not Found", h.statuses.last())
        assertTrue(h.readyEvents.isEmpty())

        val incomplete = FakeSession(services = mapOf(BACKPACK_SERVICE_UUID to setOf(BACKPACK_CTRL_UUID)))
        h.machine.attach(incomplete, retry = null)
        h.machine.onConnectionStateChange(incomplete, GATT_SUCCESS, STATE_CONNECTED)
        h.machine.onServicesDiscovered(incomplete, GATT_SUCCESS)
        assertEquals("Target Characteristics Not Found", h.statuses.last())
        assertTrue(h.readyEvents.isEmpty())
    }
}
