package kr.co.nucode.ble.peripheral.internal

import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty.Indicate
import kr.co.nucode.ble.CharacteristicProperty.Notify
import kr.co.nucode.ble.CharacteristicProperty.Read
import kr.co.nucode.ble.CharacteristicProperty.WriteWithResponse
import kr.co.nucode.ble.CharacteristicProperty.WriteWithoutResponse
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.BlePeripheralConfig
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalDescriptor
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.ValueScope
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 기대값은 peripheral-api.md §5 와 ATT 오류 코드에서 끌어냈다. 플랫폼 콜백은 가짜 서버가 부른다. */
@OptIn(ExperimentalCoroutinesApi::class)
class GattServerTest {
    private fun uuid(n: Int) = BleUuid(UUID.fromString(String.format("a7c3%04x-5c1e-4b6e-9f3a-1d2c3b4a5e60", n)))
    private val svc = uuid(0x1000)
    private val readChar = uuid(0x1002)
    private val writeChar = uuid(0x1001)
    private val notifyChar = uuid(0x1003)
    private val perChar = uuid(0x1006)
    private val readRef = LocalCharacteristicRef(svc, readChar)
    private val writeRef = LocalCharacteristicRef(svc, writeChar)
    private val notifyRef = LocalCharacteristicRef(svc, notifyChar)
    private val perRef = LocalCharacteristicRef(svc, perChar)
    private val a = CentralId("AA:AA:AA:AA:AA:AA")
    private val b = CentralId("BB:BB:BB:BB:BB:BB")
    private val cccd = BleUuid(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
    private val long = ByteArray(600) { (it % 251).toByte() }.copyOf(512)

    private val adapter = FakeAdapterPort()
    private val advertiser = FakeAdvertiser()
    private val server = FakeGattServer()
    private val events = mutableListOf<PeripheralEvent>()

    private fun service(onRead: ((CentralId) -> ByteArray)? = null) = LocalService(
        svc,
        listOf(
            LocalCharacteristic(readChar, setOf(Read), value = long, onRead = onRead, descriptors = listOf(LocalDescriptor.userDescription("long"))),
            LocalCharacteristic(writeChar, setOf(Read, WriteWithResponse, WriteWithoutResponse)),
            LocalCharacteristic(notifyChar, setOf(Read, Notify, Indicate), value = byteArrayOf(1)),
            LocalCharacteristic(perChar, setOf(Read, WriteWithResponse), value = byteArrayOf(9), valueScope = ValueScope.PerCentral),
        ),
    )

    private fun TestScope.peripheral(): PeripheralRuntime {
        val p = PeripheralRuntime(
            config = BlePeripheralConfig(operationTimeoutMillis = 1_000),
            adapterPort = adapter,
            advertiserPort = advertiser,
            serverPort = server,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { p.events.collect { events += it } }
        return p
    }

    private val cb get() = server.callbacks!!

    /** advanceUntilIdle 은 backgroundScope 의 사건 수집을 기다리지 않아 한 번 더 돌린다. */
    private fun TestScope.settle() {
        advanceUntilIdle()
        runCurrent()
    }

    private fun TestScope.connect(vararg ids: String) {
        ids.forEach { cb.onConnectionStateChange(CentralId(it), true) }
        runCurrent()
    }

    private fun TestScope.subscribe(id: CentralId, ref: LocalCharacteristicRef, bits: Int = 1) {
        cb.onDescriptorWriteRequest(id, 99, ref, cccd, false, true, 0, byteArrayOf(bits.toByte(), 0))
        runCurrent()
    }

    private fun TestScope.read(id: CentralId, ref: LocalCharacteristicRef, offset: Int = 0): FakeGattServer.Response {
        cb.onCharacteristicReadRequest(id, 7, offset, ref)
        runCurrent()
        return server.responses.last()
    }

    private suspend fun codeOf(block: suspend () -> Unit): FailureCode {
        try {
            block()
        } catch (e: BleException) {
            return e.failure.code
        }
        fail("expected BleException")
        error("unreachable")
    }

    @Test
    fun `adds open the server once and register one at a time`() = runTest {
        val p = peripheral()
        server.addStatus = null
        val first = async { p.addService(service()) }
        val second = async { p.addService(LocalService(uuid(0x2000), emptyList())) }
        runCurrent()
        assertEquals(listOf(svc), server.added)
        cb.onServiceAdded(0, svc)
        runCurrent()
        assertEquals(listOf(svc, uuid(0x2000)), server.added)
        cb.onServiceAdded(0, uuid(0x2000))
        first.await()
        second.await()
        assertEquals(1, server.opens)
        assertEquals(listOf(svc, uuid(0x2000)), p.services.value.map { it.uuid })
    }

    @Test
    fun `invalid definitions fail before the platform call`() = runTest {
        val p = peripheral()
        p.addService(service())
        assertEquals(PeripheralFailureCodes.DUPLICATE_LOCAL_ATTRIBUTE, codeOf { p.addService(LocalService(svc, emptyList())) })
        val twice = LocalService(uuid(0x2000), listOf(LocalCharacteristic(readChar, setOf(Read)), LocalCharacteristic(readChar, setOf(Read))))
        assertEquals(PeripheralFailureCodes.DUPLICATE_LOCAL_ATTRIBUTE, codeOf { p.addService(twice) })
        val appCccd = LocalService(uuid(0x3000), listOf(LocalCharacteristic(readChar, setOf(Notify), descriptors = listOf(LocalDescriptor(cccd, byteArrayOf(0, 0))))))
        assertEquals(PeripheralFailureCodes.UNSUPPORTED_DESCRIPTOR, codeOf { p.addService(appCccd) })
        assertEquals(listOf(svc), server.added)
    }

    @Test
    fun `platform add failures and missing callback`() = runTest {
        val p = peripheral()
        server.addAccepted = false
        assertEquals(PeripheralFailureCodes.SERVICE_ADD_FAILED, codeOf { p.addService(service()) })
        server.addAccepted = true
        server.addStatus = 0x101
        assertEquals(PeripheralFailureCodes.SERVICE_ADD_FAILED, codeOf { p.addService(service()) })
        server.addStatus = null
        assertEquals(FailureCode.OPERATION_TIMEOUT, codeOf { p.addService(service()) })
        assertEquals(listOf(svc), server.removed)
        assertTrue(p.services.value.isEmpty())
        server.openResult = kr.co.nucode.ble.peripheral.internal.port.OpenResult.AdapterUnavailable
    }

    @Test
    fun `server permission is checked before opening`() = runTest {
        val p = peripheral()
        adapter.roleValues = mapOf(kr.co.nucode.ble.peripheral.internal.port.PeripheralRole.Server to AdapterState.Unauthorized(true))
        assertEquals(FailureCode.PERMISSION_DENIED, codeOf { p.addService(service()) })
        assertEquals(0, server.opens)
    }

    @Test
    fun `read answers the stored value from the offset and records offset zero once`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        assertArrayEquals(long, read(a, readRef).value)
        assertArrayEquals(long.copyOfRange(510, 512), read(a, readRef, offset = 510).value)
        assertArrayEquals(ByteArray(0), read(a, readRef, offset = 512).value)
        val bad = read(a, readRef, offset = 513)
        assertEquals(0x07, bad.status)
        settle()
        assertEquals(1, events.count { it is PeripheralEvent.Read })
        assertTrue(events.any { it == PeripheralEvent.ErrorResponded(a, readRef, null, 0x07) })
    }

    @Test
    fun `onRead is called at offset zero, cached per central, and never changes the stored value`() = runTest {
        var calls = 0
        val p = peripheral()
        p.addService(service(onRead = { central -> calls++; ByteArray(30) { (central.value[0].code + calls).toByte() } }))
        connect(a.value, b.value)
        val first = read(a, readRef).value!!
        read(b, readRef)
        assertArrayEquals(first.copyOfRange(10, 30), read(a, readRef, offset = 10).value)
        assertEquals(2, calls)
        read(a, readRef)
        assertEquals(3, calls)
        p.setValue(readRef, byteArrayOf(5))
        p.addService(LocalService(uuid(0x2000), listOf(LocalCharacteristic(readChar, setOf(Read), onRead = { error("boom") }))))
        val failed = read(a, LocalCharacteristicRef(uuid(0x2000), readChar))
        assertEquals(0x0E, failed.status)
    }

    @Test
    fun `writes are stored, answered only when needed, and recorded with the write kind`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        cb.onCharacteristicWriteRequest(a, 1, writeRef, false, true, 0, byteArrayOf(1, 2))
        cb.onCharacteristicWriteRequest(a, 2, writeRef, false, false, 0, byteArrayOf(3))
        runCurrent()
        assertEquals(listOf(1), server.responses.map { it.requestId })
        assertArrayEquals(byteArrayOf(3), read(a, writeRef).value)
        settle()
        val writes = events.filterIsInstance<PeripheralEvent.Write>()
        assertEquals(listOf(true, false), writes.map { it.withResponse })
        cb.onCharacteristicWriteRequest(a, 3, writeRef, false, true, 0, ByteArray(513))
        runCurrent()
        assertEquals(0x0D, server.responses.last().status)
        cb.onCharacteristicWriteRequest(a, 4, readRef, false, true, 0, byteArrayOf(1))
        runCurrent()
        assertEquals(0x03, server.responses.last().status)
    }

    @Test
    fun `long writes are assembled per central and stored on execute`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        val part1 = ByteArray(300) { 1 }
        val part2 = ByteArray(200) { 2 }
        cb.onCharacteristicWriteRequest(a, 1, writeRef, true, true, 0, part1)
        cb.onCharacteristicWriteRequest(b, 1, writeRef, true, true, 0, byteArrayOf(7))
        cb.onCharacteristicWriteRequest(a, 2, writeRef, true, true, 300, part2)
        runCurrent()
        assertEquals(300, server.responses[2].offset)
        assertArrayEquals(part2, server.responses[2].value)
        cb.onExecuteWrite(a, 3, true)
        cb.onExecuteWrite(b, 3, false)
        runCurrent()
        assertArrayEquals(part1 + part2, read(a, writeRef).value)
        settle()
        assertEquals(listOf(500), events.filterIsInstance<PeripheralEvent.Write>().map { it.value.size })

        cb.onCharacteristicWriteRequest(a, 4, writeRef, true, true, 0, ByteArray(512))
        cb.onCharacteristicWriteRequest(a, 5, writeRef, true, true, 512, ByteArray(88))
        runCurrent()
        assertEquals(0x0D, server.responses.last().status)
        cb.onCharacteristicWriteRequest(a, 6, writeRef, true, true, 5, ByteArray(3))
        runCurrent()
        assertEquals(0x07, server.responses.last().status)
    }

    @Test
    fun `cccd writes manage subscriptions per central`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        assertEquals(setOf(notifyRef), p.centrals.value.first { it.id == a }.subscriptions)
        assertTrue(p.centrals.value.first { it.id == b }.subscriptions.isEmpty())
        cb.onDescriptorReadRequest(a, 5, 0, notifyRef, cccd)
        runCurrent()
        assertArrayEquals(byteArrayOf(1, 0), server.responses.last().value)
        subscribe(a, notifyRef, bits = 0)
        subscribe(a, readRef)
        assertEquals(0xFD, server.responses.last().status)
        cb.onDescriptorWriteRequest(a, 6, readRef, LocalDescriptor.USER_DESCRIPTION_UUID, false, true, 0, byteArrayOf(1))
        runCurrent()
        assertEquals(0x03, server.responses.last().status)
        cb.onDescriptorReadRequest(a, 7, 0, readRef, LocalDescriptor.USER_DESCRIPTION_UUID)
        runCurrent()
        assertArrayEquals("long".encodeToByteArray(), server.responses.last().value)
        settle()
        assertEquals(
            listOf(PeripheralEvent.Subscribed(a, notifyRef), PeripheralEvent.Unsubscribed(a, notifyRef)),
            events.filter { it is PeripheralEvent.Subscribed || it is PeripheralEvent.Unsubscribed },
        )
    }

    @Test
    fun `notify sends to subscribers one at a time and waits for the sent callback`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        subscribe(b, notifyRef, bits = 2)
        server.sentStatus = null
        val result = async { p.notify(notifyRef, byteArrayOf(4)) }
        runCurrent()
        assertEquals(1, server.sent.size)
        cb.onNotificationSent(a, 0)
        runCurrent()
        assertEquals(2, server.sent.size)
        assertEquals(listOf(false, true), server.sent.map { it.confirm })
        cb.onNotificationSent(b, 0x101)
        val r = result.await()
        assertEquals(listOf(a), r.sentTo)
        assertEquals(PeripheralFailureCodes.NOTIFY_FAILED, r.failed.getValue(b).code)
        assertArrayEquals(byteArrayOf(4), read(a, notifyRef).value)
    }

    @Test
    fun `notify validates length scope and target before changing anything`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        assertEquals(FailureCode.PAYLOAD_TOO_LARGE, codeOf { p.notify(notifyRef, ByteArray(21)) })
        assertArrayEquals(byteArrayOf(1), read(a, notifyRef).value)
        assertEquals(0, server.sent.size)
        cb.onMtuChanged(a, 517)
        runCurrent()
        assertEquals(514, p.centrals.value.first { it.id == a }.maxNotifyLength)
        assertEquals(listOf(a), p.notify(notifyRef, ByteArray(500)).sentTo)
        assertEquals(FailureCode.PAYLOAD_TOO_LARGE, codeOf { p.notify(notifyRef, ByteArray(513)) })
        assertEquals(PeripheralFailureCodes.INVALID_VALUE_SCOPE, codeOf { p.notify(notifyRef, byteArrayOf(1), central = a) })
        assertEquals(PeripheralFailureCodes.LOCAL_ATTRIBUTE_NOT_FOUND, codeOf { p.notify(LocalCharacteristicRef(svc, uuid(0x9999)), byteArrayOf(1)) })
        val perNotify = LocalService(uuid(0x2000), listOf(LocalCharacteristic(notifyChar, setOf(Notify), valueScope = ValueScope.PerCentral)))
        p.addService(perNotify)
        val perRef2 = LocalCharacteristicRef(uuid(0x2000), notifyChar)
        assertEquals(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED, codeOf { p.notify(perRef2, byteArrayOf(1), central = CentralId("CC")) })
        assertEquals(PeripheralFailureCodes.NOT_SUBSCRIBED, codeOf { p.notify(perRef2, byteArrayOf(1), central = b) })
        assertEquals(0, p.notify(perRef2, byteArrayOf(1)).sentTo.size)
    }

    @Test
    fun `notify failures stay per central`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        server.notifyCode = 4
        assertEquals(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED, p.notify(notifyRef, byteArrayOf(1)).failed.getValue(a).code)
        server.notifyCode = 0
        server.sentStatus = null
        assertEquals(FailureCode.OPERATION_TIMEOUT, p.notify(notifyRef, byteArrayOf(1)).failed.getValue(a).code)
        val pending = async { p.notify(notifyRef, byteArrayOf(2)) }
        runCurrent()
        cb.onConnectionStateChange(a, false)
        assertEquals(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED, pending.await().failed.getValue(a).code)
    }

    @Test
    fun `a sent callback that arrives after the timeout is not taken as the next notification's`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        server.sentStatus = null
        assertEquals(FailureCode.OPERATION_TIMEOUT, p.notify(notifyRef, byteArrayOf(1)).failed.getValue(a).code)
        val second = async { p.notify(notifyRef, byteArrayOf(2)) }
        runCurrent()
        assertEquals("OS 가 앞 알림을 아직 보내는 중이라 다음 알림은 늦은 콜백을 기다린다", 1, server.sent.size)
        cb.onNotificationSent(a, 0)
        runCurrent()
        assertEquals(2, server.sent.size)
        assertTrue("늦은 콜백이 둘째 알림을 끝내면 안 된다", !second.isCompleted)
        cb.onNotificationSent(a, 0)
        assertEquals(listOf(a), second.await().sentTo)
    }

    @Test
    fun `a sent callback that never comes back holds the next notification only up to the timeout`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        server.sentStatus = null
        assertEquals(FailureCode.OPERATION_TIMEOUT, p.notify(notifyRef, byteArrayOf(1)).failed.getValue(a).code)
        server.sentStatus = 0
        assertEquals(listOf(a), p.notify(notifyRef, byteArrayOf(2)).sentTo)
        assertEquals(2, server.sent.size)
        assertEquals(listOf(a), p.notify(notifyRef, byteArrayOf(3)).sentTo)
    }

    @Test
    fun `a central that unsubscribes before its turn is neither sent to nor reported`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        subscribe(b, notifyRef)
        server.sentStatus = null
        val first = async { p.notify(notifyRef, byteArrayOf(1)) }
        runCurrent()
        val second = async { p.notify(notifyRef, byteArrayOf(2)) }
        runCurrent()
        subscribe(b, notifyRef, bits = 0)
        cb.onNotificationSent(a, 0)
        runCurrent()
        cb.onNotificationSent(a, 0)
        val r1 = first.await()
        val r2 = second.await()
        assertEquals(listOf(a), r1.sentTo)
        assertEquals(emptyMap<CentralId, Any>(), r1.failed)
        assertEquals(listOf(a), r2.sentTo)
        assertEquals(emptyMap<CentralId, Any>(), r2.failed)
        assertEquals(listOf(a.value, a.value), server.sent.map { it.central })
    }

    @Test
    fun `a central that disconnects before its turn is neither sent to nor reported`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        subscribe(b, notifyRef)
        server.sentStatus = null
        val first = async { p.notify(notifyRef, byteArrayOf(1)) }
        runCurrent()
        cb.onConnectionStateChange(b, false)
        runCurrent()
        cb.onNotificationSent(a, 0)
        val r = first.await()
        assertEquals(listOf(a), r.sentTo)
        assertEquals(emptyMap<CentralId, Any>(), r.failed)
        assertEquals(listOf(a.value), server.sent.map { it.central })
    }

    @Test
    fun `close during a notify returns the result with the rest failed as closed`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        subscribe(b, notifyRef)
        server.sentStatus = null
        val result = async { p.notify(notifyRef, byteArrayOf(1)) }
        runCurrent()
        cb.onNotificationSent(a, 0)
        runCurrent()
        assertEquals(2, server.sent.size)
        p.close()
        val r = result.await()
        assertEquals(listOf(a), r.sentTo)
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, r.failed.getValue(b).code)
    }

    @Test
    fun `a cancelled caller does not cut a started notification`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        subscribe(a, notifyRef)
        subscribe(b, notifyRef)
        server.sentStatus = null
        val job = launch { p.notify(notifyRef, byteArrayOf(1)) }
        runCurrent()
        job.cancel()
        cb.onNotificationSent(a, 0)
        runCurrent()
        assertEquals(2, server.sent.size)
    }

    @Test
    fun `per central values are copied at join and dropped at leave`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value, b.value)
        cb.onCharacteristicWriteRequest(a, 1, perRef, false, true, 0, byteArrayOf(1))
        runCurrent()
        assertArrayEquals(byteArrayOf(1), read(a, perRef).value)
        assertArrayEquals(byteArrayOf(9), read(b, perRef).value)
        p.setValue(perRef, byteArrayOf(2), central = b)
        assertArrayEquals(byteArrayOf(1), read(a, perRef).value)
        assertArrayEquals(byteArrayOf(2), read(b, perRef).value)
        assertEquals(PeripheralFailureCodes.INVALID_VALUE_SCOPE, codeOf { p.setValue(writeRef, byteArrayOf(1), central = a) })
        assertEquals(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED, codeOf { p.setValue(perRef, byteArrayOf(1), central = CentralId("CC")) })
        p.setValue(perRef, byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3), read(a, perRef).value)
        cb.onConnectionStateChange(a, false)
        connect(a.value)
        assertArrayEquals(byteArrayOf(3), read(a, perRef).value)
    }

    @Test
    fun `disconnect removes the central and its state`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        cb.onCharacteristicWriteRequest(a, 1, writeRef, true, true, 0, byteArrayOf(1))
        cb.onConnectionStateChange(a, false)
        connect(a.value)
        cb.onExecuteWrite(a, 2, true)
        runCurrent()
        assertTrue(p.centrals.value.single().subscriptions.isEmpty())
        settle()
        assertTrue(events.filterIsInstance<PeripheralEvent.Write>().isEmpty())
        assertEquals(
            listOf(PeripheralEvent.Connected(a), PeripheralEvent.Disconnected(a), PeripheralEvent.Connected(a)),
            events.filter { it is PeripheralEvent.Connected || it is PeripheralEvent.Disconnected },
        )
    }

    @Test
    fun `bluetooth off closes the server and keeps the service list, on re-adds the services`() = runTest {
        val p = peripheral()
        p.addService(service())
        p.startAdvertising(AdvertiseRequest())
        connect(a.value)
        adapter.change(AdapterState.PoweredOff)
        settle()
        assertEquals(1, server.closes)
        assertTrue(p.centrals.value.isEmpty())
        assertEquals(listOf(svc), p.services.value.map { it.uuid })
        assertTrue(events.toString(), events.contains(PeripheralEvent.Disconnected(a)))
        adapter.change(AdapterState.Ready)
        settle()
        assertEquals(2, server.opens)
        assertEquals(listOf(svc, svc), server.added)
        assertTrue(p.advertisingState.value is AdvertisingState.Idle)
    }

    @Test
    fun `a service that fails to come back is reported and dropped`() = runTest {
        val p = peripheral()
        p.addService(service())
        adapter.change(AdapterState.PoweredOff)
        settle()
        server.addStatus = 0x101
        adapter.change(AdapterState.Ready)
        settle()
        assertTrue(p.services.value.isEmpty())
        val failed = events.filterIsInstance<PeripheralEvent.ServiceRestoreFailed>().single()
        assertEquals(svc, failed.serviceUuid)
        assertEquals(PeripheralFailureCodes.SERVICE_ADD_FAILED, failed.failure.code)
    }

    @Test
    fun `remove forgets subscriptions, remove all keeps the server open`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        p.removeService(svc)
        p.removeService(svc)
        assertEquals(listOf(svc), server.removed)
        assertTrue(p.centrals.value.single().subscriptions.isEmpty())
        assertEquals(PeripheralFailureCodes.LOCAL_ATTRIBUTE_NOT_FOUND, codeOf { p.setValue(readRef, byteArrayOf(1)) })
        p.addService(service())
        p.removeAllServices()
        assertEquals(0, server.closes)
        assertEquals(1, server.clears)
        assertTrue(p.services.value.isEmpty())
        p.addService(service())
        assertEquals(1, server.opens)
    }

    @Test
    fun `close shuts the server and later commands fail closed`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        p.close()
        settle()
        assertEquals(1, server.closes)
        assertTrue(p.services.value.isEmpty())
        assertTrue(p.centrals.value.isEmpty())
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, codeOf { p.addService(service()) })
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, codeOf { p.notify(notifyRef, byteArrayOf(1)) })
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, codeOf { p.setValue(notifyRef, byteArrayOf(1)) })
    }

    @Test
    fun `remove commands after close return without failure and touch nothing`() = runTest {
        val p = peripheral()
        p.addService(service())
        p.close()
        p.removeService(svc)
        settle()
        p.removeService(svc)
        p.removeAllServices()
        assertTrue(server.removed.isEmpty())
        assertEquals(1, server.clears)
        assertTrue(p.services.value.isEmpty())
    }

    // 리뷰 지적 회귀 시험 6건.

    @Test
    fun `an add that runs before the restore still brings the old services back first`() = runTest {
        val p = peripheral()
        p.addService(service())
        adapter.change(AdapterState.PoweredOff)
        settle()
        adapter.value = AdapterState.Ready
        p.addService(LocalService(uuid(0x3000), emptyList()))
        settle()
        assertEquals(listOf(svc, svc, uuid(0x3000)), server.added)
        assertEquals(listOf(svc, uuid(0x3000)), p.services.value.map { it.uuid })
    }

    @Test
    fun `bluetooth off during restore keeps the list for the next on`() = runTest {
        val p = peripheral()
        p.addService(service())
        p.addService(LocalService(uuid(0x2000), emptyList()))
        adapter.change(AdapterState.PoweredOff)
        settle()
        server.addStatus = null
        adapter.change(AdapterState.Ready)
        runCurrent()
        adapter.change(AdapterState.PoweredOff)
        settle()
        assertEquals(listOf(svc, uuid(0x2000)), p.services.value.map { it.uuid })
        assertTrue(events.none { it is PeripheralEvent.ServiceRestoreFailed })
        server.addStatus = 0
        server.added.clear()
        adapter.change(AdapterState.Ready)
        settle()
        assertEquals(listOf(svc, uuid(0x2000)), server.added)
    }

    @Test
    fun `remove during restore waits for it and then takes the service off the platform`() = runTest {
        val p = peripheral()
        p.addService(service())
        p.addService(LocalService(uuid(0x2000), emptyList()))
        adapter.change(AdapterState.PoweredOff)
        settle()
        server.addStatus = null
        server.added.clear()
        adapter.change(AdapterState.Ready)
        runCurrent()
        val removal = async { p.removeService(uuid(0x2000)) }
        runCurrent()
        cb.onServiceAdded(0, svc)
        runCurrent()
        assertTrue(server.removed.isEmpty())
        cb.onServiceAdded(0, uuid(0x2000))
        removal.await()
        settle()
        assertEquals(listOf(svc, uuid(0x2000)), server.added)
        assertEquals(listOf(uuid(0x2000)), server.removed)
        assertEquals(listOf(svc), p.services.value.map { it.uuid })
    }

    @Test
    fun `a queued notify cancelled by its caller still sends and changes the value in order`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        server.sentStatus = null
        val first = async { p.notify(notifyRef, byteArrayOf(1)) }
        runCurrent()
        val second = launch { p.notify(notifyRef, byteArrayOf(2)) }
        runCurrent()
        assertArrayEquals(byteArrayOf(1), read(a, notifyRef).value)
        second.cancel()
        cb.onNotificationSent(a, 0)
        runCurrent()
        cb.onNotificationSent(a, 0)
        first.await()
        settle()
        assertEquals(listOf(1, 2), server.sent.map { it.value[0].toInt() })
        assertArrayEquals(byteArrayOf(2), read(a, notifyRef).value)
    }

    @Test
    fun `a notify queued when bluetooth turns off fails with adapter unavailable`() = runTest {
        val p = peripheral()
        p.addService(service())
        connect(a.value)
        subscribe(a, notifyRef)
        server.sentStatus = null
        val first = async { p.notify(notifyRef, byteArrayOf(1)) }
        runCurrent()
        val second = async { p.notify(notifyRef, byteArrayOf(2)) }
        runCurrent()
        adapter.change(AdapterState.PoweredOff)
        settle()
        assertEquals(FailureCode.ADAPTER_UNAVAILABLE, first.await().failed.getValue(a).code)
        assertEquals(FailureCode.ADAPTER_UNAVAILABLE, second.await().failed.getValue(a).code)
        assertEquals(1, server.sent.size)
    }

    @Test
    fun `commands queued behind a lock fail closed and do not reopen the server`() = runTest {
        val p = peripheral()
        server.addStatus = null
        val first = async { codeOf { p.addService(service()) } }
        runCurrent()
        val second = async { codeOf { p.addService(LocalService(uuid(0x2000), emptyList())) } }
        runCurrent()
        p.close()
        settle()
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, first.await())
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, second.await())
        assertEquals(1, server.opens)
        assertEquals(listOf(svc), server.added)
    }

    @Test
    fun `bluetooth off during the restore inside an add fails the add with adapter unavailable`() = runTest {
        val p = peripheral()
        p.addService(service())
        adapter.change(AdapterState.PoweredOff)
        settle()
        adapter.value = AdapterState.Ready
        server.addStatus = null
        val add = async { codeOf { p.addService(LocalService(uuid(0x3000), emptyList())) } }
        runCurrent()
        // 실제 드라이버처럼 꺼진 동안에는 서버를 열지 못한다.
        server.openResult = kr.co.nucode.ble.peripheral.internal.port.OpenResult.AdapterUnavailable
        adapter.change(AdapterState.PoweredOff)
        settle()
        assertEquals(FailureCode.ADAPTER_UNAVAILABLE, add.await())
        assertEquals(listOf(svc), p.services.value.map { it.uuid })
    }
}
