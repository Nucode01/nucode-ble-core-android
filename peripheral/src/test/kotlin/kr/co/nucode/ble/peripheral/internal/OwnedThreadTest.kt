package kr.co.nucode.ble.peripheral.internal

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.BlePeripheralConfig
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import org.junit.Assert.assertEquals
import org.junit.Test

/** 시험 디스패처 없이 모듈 전용 스레드로 돈다. 플랫폼 콜백은 다른 스레드에서 온다. */
class OwnedThreadTest {
    @Test(timeout = 5_000)
    fun `commands run on the module thread and close from another thread finishes`() = runBlocking {
        val advertiser = FakeAdvertiser().apply { autoResult = null }
        val p = PeripheralRuntime(BlePeripheralConfig(), FakeAdapterPort(), advertiser, FakeGattServer())
        val callbackThread = Thread {
            while (advertiser.pendingResult == null) Thread.sleep(5)
            advertiser.pendingResult!!.invoke(kr.co.nucode.ble.peripheral.internal.port.AdvertiseResult.Started)
        }.apply { start() }
        p.startAdvertising(AdvertiseRequest())
        callbackThread.join()
        assertEquals(AdvertisingState.Advertising(AdvertiseRequest()), p.advertisingState.value)
        p.close()
        p.stopAdvertising()
        val code = try {
            p.startAdvertising(AdvertiseRequest())
            null
        } catch (e: BleException) {
            e.failure.code
        }
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, code)
    }

    @Test(timeout = 5_000)
    fun `a command queued on the owned thread fails closed instead of being rejected`() = runBlocking {
        val server = FakeGattServer().apply { addStatus = null }
        val p = PeripheralRuntime(BlePeripheralConfig(), FakeAdapterPort(), FakeAdvertiser(), server)
        val svc = kr.co.nucode.ble.BleUuid(java.util.UUID.randomUUID())
        val other = kr.co.nucode.ble.BleUuid(java.util.UUID.randomUUID())
        suspend fun codeOf(block: suspend () -> Unit): Any? = try {
            block(); null
        } catch (e: BleException) {
            e.failure.code
        } catch (e: Throwable) {
            e
        }
        val first = async(kotlinx.coroutines.Dispatchers.Default) { codeOf { p.addService(kr.co.nucode.ble.peripheral.LocalService(svc, emptyList())) } }
        while (server.added.isEmpty()) Thread.sleep(5)
        val second = async(kotlinx.coroutines.Dispatchers.Default) { codeOf { p.addService(kr.co.nucode.ble.peripheral.LocalService(other, emptyList())) } }
        Thread.sleep(50)
        p.close()
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, first.await())
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, second.await())
    }
}
