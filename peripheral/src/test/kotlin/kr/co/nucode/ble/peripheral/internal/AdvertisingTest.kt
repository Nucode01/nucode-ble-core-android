package kr.co.nucode.ble.peripheral.internal

import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.Retryability
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.BlePeripheralConfig
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.internal.port.AdvertiseResult
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole
import kr.co.nucode.ble.peripheral.internal.port.StartCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdvertisingTest {
    private val service = BleUuid(UUID.fromString("a7c31000-5c1e-4b6e-9f3a-1d2c3b4a5e60"))
    private val request = AdvertiseRequest(serviceUuids = listOf(service))
    private val adapter = FakeAdapterPort()
    private val advertiser = FakeAdvertiser()

    private fun TestScope.peripheral() = PeripheralRuntime(
        config = BlePeripheralConfig(operationTimeoutMillis = 1_000),
        adapterPort = adapter,
        advertiserPort = advertiser,
        serverPort = FakeGattServer(),
        dispatcher = StandardTestDispatcher(testScheduler),
    )

    private suspend fun failureOf(block: suspend () -> Unit): FailureCode {
        try {
            block()
        } catch (e: BleException) {
            return e.failure.code
        }
        fail("expected BleException")
        error("unreachable")
    }

    @Test
    fun `start reaches advertising and the same request again is a no-op`() = runTest {
        val p = peripheral()
        p.startAdvertising(request)
        assertEquals(AdvertisingState.Advertising(request), p.advertisingState.value)
        p.startAdvertising(AdvertiseRequest(serviceUuids = listOf(service)))
        assertEquals(1, advertiser.started.size)
    }

    @Test
    fun `a different request while advertising fails and keeps the running one`() = runTest {
        val p = peripheral()
        p.startAdvertising(request)
        val code = failureOf { p.startAdvertising(AdvertiseRequest(serviceUuids = listOf(service), connectable = false)) }
        assertEquals(PeripheralFailureCodes.ADVERTISING_ALREADY_RUNNING, code)
        assertEquals(AdvertisingState.Advertising(request), p.advertisingState.value)
    }

    @Test
    fun `oversized data fails before the platform call and is not truncated`() = runTest {
        val p = peripheral()
        val big = AdvertiseRequest(serviceUuids = listOf(service), manufacturerData = mapOf(0x0059 to ByteArray(10)))
        assertEquals(PeripheralFailureCodes.ADVERTISING_DATA_TOO_LARGE, failureOf { p.startAdvertising(big) })
        assertEquals(0, advertiser.started.size)
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
    }

    @Test
    fun `platform start failure codes map and leave the failure in idle`() = runTest {
        val p = peripheral()
        val expected = mapOf(
            1 to PeripheralFailureCodes.ADVERTISING_DATA_TOO_LARGE,
            2 to PeripheralFailureCodes.ADVERTISING_TOO_MANY_ADVERTISERS,
            4 to PeripheralFailureCodes.ADVERTISING_START_FAILED,
            5 to PeripheralFailureCodes.ADVERTISING_UNSUPPORTED,
        )
        expected.forEach { (errorCode, code) ->
            advertiser.autoResult = AdvertiseResult.Failed(errorCode)
            assertEquals(code, failureOf { p.startAdvertising(request) })
            val idle = p.advertisingState.value as AdvertisingState.Idle
            assertEquals(code, idle.lastFailure?.code)
            assertEquals(errorCode, (idle.lastFailure?.platformDetail as kr.co.nucode.ble.PlatformDetail.Android).statusCode)
        }
    }

    @Test
    fun `missing start callback times out and stops the platform advertisement`() = runTest {
        val p = peripheral()
        advertiser.autoResult = null
        assertEquals(FailureCode.OPERATION_TIMEOUT, failureOf { p.startAdvertising(request) })
        assertEquals(1, advertiser.stops)
    }

    @Test
    fun `adapter and permission are checked before the platform call`() = runTest {
        val p = peripheral()
        adapter.value = AdapterState.PoweredOff
        assertEquals(FailureCode.ADAPTER_UNAVAILABLE, failureOf { p.startAdvertising(request) })
        adapter.value = AdapterState.Ready
        adapter.roleValues = mapOf(PeripheralRole.Advertise to AdapterState.Unauthorized(canRequest = false))
        try {
            p.startAdvertising(request)
            fail("expected BleException")
        } catch (e: BleException) {
            assertEquals(FailureCode.PERMISSION_DENIED, e.failure.code)
            assertEquals(Retryability.Never, e.failure.retryability)
        }
        adapter.roleValues = emptyMap()
        advertiser.nextCall = StartCall.Unsupported
        assertEquals(PeripheralFailureCodes.ADVERTISING_UNSUPPORTED, failureOf { p.startAdvertising(request) })
        assertEquals(0, advertiser.started.size)
    }

    @Test
    fun `server permission alone does not block advertising`() = runTest {
        val p = peripheral()
        adapter.roleValues = mapOf(PeripheralRole.Server to AdapterState.Unauthorized(canRequest = true))
        p.startAdvertising(request)
        assertEquals(AdvertisingState.Advertising(request), p.advertisingState.value)
    }

    @Test
    fun `bluetooth off ends advertising with a failure and it does not restart when back on`() = runTest {
        val p = peripheral()
        p.startAdvertising(request)
        adapter.change(AdapterState.PoweredOff)
        advanceUntilIdle()
        val idle = p.advertisingState.value as AdvertisingState.Idle
        assertEquals(PeripheralFailureCodes.ADVERTISING_STOPPED_BY_ADAPTER, idle.lastFailure?.code)
        assertEquals(AdapterState.PoweredOff, p.adapterState.value)
        adapter.change(AdapterState.Ready)
        advanceUntilIdle()
        assertEquals(1, advertiser.started.size)
        assertEquals(idle, p.advertisingState.value)
    }

    @Test
    fun `stop is idempotent and returns to idle without failure`() = runTest {
        val p = peripheral()
        p.stopAdvertising()
        p.startAdvertising(request)
        p.stopAdvertising()
        p.stopAdvertising()
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
    }

    @Test
    fun `stop during a pending start fails the start and stays idle without failure`() = runTest {
        val p = peripheral()
        advertiser.autoResult = null
        val start = async { failureOf { p.startAdvertising(request) } }
        runCurrent()
        p.stopAdvertising()
        assertEquals(PeripheralFailureCodes.ADVERTISING_START_FAILED, start.await())
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
    }

    @Test
    fun `close stops advertising and later commands fail closed`() = runTest {
        val p = peripheral()
        p.startAdvertising(request)
        p.close()
        p.close()
        advanceUntilIdle()
        assertFalse(adapter.listening)
        assertEquals(1, advertiser.stops)
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, failureOf { p.startAdvertising(request) })
    }

    @Test
    fun `stop after close returns without failure and touches nothing`() = runTest {
        val p = peripheral()
        p.startAdvertising(request)
        p.close()
        p.stopAdvertising()
        advanceUntilIdle()
        p.stopAdvertising()
        assertEquals(1, advertiser.stops)
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
    }

    @Test
    fun `close during a pending start fails it closed`() = runTest {
        val p = peripheral()
        advertiser.autoResult = null
        val start = async { failureOf { p.startAdvertising(request) } }
        runCurrent()
        p.close()
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, start.await())
    }

    @Test
    fun `late platform callback after close is ignored`() = runTest {
        val p = peripheral()
        advertiser.autoResult = null
        val start = async { failureOf { p.startAdvertising(request) } }
        runCurrent()
        p.close()
        start.await()
        advertiser.pendingResult?.invoke(AdvertiseResult.Started)
        advanceUntilIdle()
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
    }

    @Test
    fun `bluetooth off stops advertising for an app without the server permission`() = runTest {
        val p = peripheral()
        adapter.roleValues = mapOf(PeripheralRole.Server to AdapterState.Unauthorized(canRequest = true))
        p.startAdvertising(request)
        adapter.change(AdapterState.PoweredOff)
        advanceUntilIdle()
        assertEquals(PeripheralFailureCodes.ADVERTISING_STOPPED_BY_ADAPTER, (p.advertisingState.value as AdvertisingState.Idle).lastFailure?.code)
        assertEquals(1, advertiser.stops)
        adapter.change(AdapterState.Ready)
        advanceUntilIdle()
        p.startAdvertising(request)
        assertEquals(2, advertiser.started.size)
    }

    @Test
    fun `caller cancellation during a pending start stops the platform advertisement`() = runTest {
        val p = peripheral()
        advertiser.autoResult = null
        val job = launch { p.startAdvertising(request) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertEquals(1, advertiser.stops)
        advertiser.pendingResult?.invoke(AdvertiseResult.Started)
        advanceUntilIdle()
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
        advertiser.autoResult = AdvertiseResult.Started
        p.startAdvertising(request)
        assertEquals(AdvertisingState.Advertising(request), p.advertisingState.value)
    }

    @Test
    fun `close while advertising publishes idle`() = runTest {
        val p = peripheral()
        p.startAdvertising(request)
        p.close()
        advanceUntilIdle()
        assertEquals(AdvertisingState.Idle(null), p.advertisingState.value)
    }
}
