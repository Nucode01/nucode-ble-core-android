package kr.co.nucode.ble.sample

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * coverage.json `peripheral.adapter-toggle` 의 Android 확인. 서비스 lab 을 등록하고 광고하는 중에 블루투스를 끄고 켠다.
 * 인자 `adapterToggle=true` 일 때만 돈다(이 폰의 블루투스를 끄므로 일반 실행에서 뺀다).
 * 끄고 켜기는 시험 프로세스의 셸 권한(`cmd bluetooth_manager`)으로 한다. 시험이 어디서 끝나도 finally 가 블루투스를 다시 켠다.
 * 관찰한 사건은 logcat 태그 [TAG] 에 `+<ms> <흐름> <값>` 으로 남긴다.
 */
class PeripheralAdapterToggleTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 180_000)
    fun advertisingStopsAndServicesComeBack(): Unit = runBlocking {
        assumeTrue(
            "Pass -e adapterToggle true to run (turns this phone's Bluetooth off and on)",
            InstrumentationRegistry.getArguments().getString("adapterToggle") == "true",
        )
        val lab = roleRepository().gatts.getValue("lab")
        val service = lab.localService("lab")
        val peripheral = AndroidBlePeripheralFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val start = SystemClock.elapsedRealtime()
        val events = mutableListOf<PeripheralEvent>()
        fun log(flow: String, value: Any?) = Log.i(TAG, "+${SystemClock.elapsedRealtime() - start} $flow $value")
        try {
            listOf(
                scope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.adapterState.collect { log("adapter", it) } },
                scope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.advertisingState.collect { log("advertising", it) } },
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    peripheral.services.collect { list -> log("services", list.map { lab.serviceSymbol(it.uuid) }) }
                },
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    peripheral.events.collect { synchronized(events) { events += it }; log("event", it) }
                },
            )
            awaitAdapterReady(peripheral.adapterState)
            peripheral.addService(service)
            peripheral.startAdvertising(AdvertiseRequest(serviceUuids = listOf(service.uuid)))
            assertTrue("${peripheral.advertisingState.value}", peripheral.advertisingState.value is AdvertisingState.Advertising)

            log("step", "disable")
            shell("cmd bluetooth_manager disable")
            withTimeout(STATE_TIMEOUT_MS) { peripheral.adapterState.first { it != AdapterState.Ready && it != AdapterState.Unknown } }
            val stopped = withTimeout(STATE_TIMEOUT_MS) { peripheral.advertisingState.first { it is AdvertisingState.Idle } } as AdvertisingState.Idle
            assertEquals(PeripheralFailureCodes.ADVERTISING_STOPPED_BY_ADAPTER, stopped.lastFailure?.code)
            assertEquals("꺼져도 등록 의도는 남는다", listOf(service.uuid), peripheral.services.value.map { it.uuid })

            log("step", "enable")
            shell("cmd bluetooth_manager enable")
            withTimeout(STATE_TIMEOUT_MS) { peripheral.adapterState.first { it == AdapterState.Ready } }
            // 재등록은 Ready 뒤 모듈 스레드에서 돈다. 실패면 ServiceRestoreFailed 가 나고 services 에서 빠진다.
            SystemClock.sleep(RESTORE_SETTLE_MS)
            log("step", "settled")
            assertEquals(listOf(service.uuid), peripheral.services.value.map { it.uuid })
            assertTrue("재등록 실패 사건이 없어야 한다: $events", synchronized(events) { events.none { it is PeripheralEvent.ServiceRestoreFailed } })
            assertTrue("켜져도 광고는 다시 시작하지 않는다", peripheral.advertisingState.value is AdvertisingState.Idle)
        } finally {
            shell("cmd bluetooth_manager enable")
            shell("cmd bluetooth_manager wait-for-state:STATE_ON")
            peripheral.close()
            scope.cancel()
        }
    }

    /** adb shell 과 같은 셸 사용자로 실행하고 끝날 때까지 기다린다. */
    private fun shell(command: String): String {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val out = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
        Log.i(TAG, "shell $command -> ${out.trim()}")
        return out
    }

    private companion object {
        const val TAG = "BlePeripheralToggle"
        const val STATE_TIMEOUT_MS = 20_000L
        const val RESTORE_SETTLE_MS = 3_000L
    }
}
