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

    /** 명령 진입과 close 가 겹쳐도 호출자는 PERIPHERAL_CLOSED 또는 결과를 받는다. 실행기가 닫혀 생긴 취소를 받으면 안 된다. */
    @Test(timeout = 60_000)
    fun `a command racing close fails closed and is never cancelled`() = runBlocking {
        val wrong = mutableListOf<String>()
        repeat(RACE_ROUNDS) { round ->
            val p = PeripheralRuntime(BlePeripheralConfig(), FakeAdapterPort(), FakeAdvertiser(), FakeGattServer())
            val gate = java.util.concurrent.CyclicBarrier(2)
            val closer = Thread { gate.await(); p.close() }.apply { start() }
            val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                gate.await()
                try {
                    p.stopAdvertising()
                    p.startAdvertising(AdvertiseRequest())
                    "ok"
                } catch (e: BleException) {
                    e.failure.code.value
                } catch (e: Throwable) {
                    "${e::class.java.simpleName}: ${e.message}"
                }
            }
            closer.join()
            if (outcome != "ok" && outcome != PeripheralFailureCodes.PERIPHERAL_CLOSED.value) wrong += "round $round: $outcome"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    private companion object {
        const val RACE_ROUNDS = 2_000
    }
}
