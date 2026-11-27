package kr.co.nucode.ble.sample

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * 여러 central 동시 연결 확인의 Android 대상. lab 을 올려 광고하고, 서로 다른 central 2개가 lab.tx 를 구독할 때까지(최대 120초) 기다린 뒤
 * notify(lab.tx, 01) 를 한 번 한다. 결과 줄은 logcat 태그 [TAG] 의 `RESULT|multiTarget|…`. 판정은 하지 않는다.
 * central 주소는 실행마다 달라 순서 번호(c1, c2 …)로 남긴다. 인자 `multiTarget=true` 일 때만 돈다.
 */
class PeripheralMultiCentralTargetTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 300_000)
    fun notifyTwoSubscribers(): Unit = runBlocking {
        assumeTrue("Pass -e multiTarget true to run (waits for two centrals)", InstrumentationRegistry.getArguments().getString("multiTarget") == "true")
        val results = DeviceCheckResults(TAG)
        fun line(value: String) = results.line("multiTarget", value)
        val lab = roleRepository().gatts.getValue("lab")
        val service = lab.localService("lab")
        val tx = LocalCharacteristicRef(DeviceCheckResults.LAB, DeviceCheckResults.LAB_TX)
        val peripheral = AndroidBlePeripheralFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val names = LinkedHashMap<CentralId, String>()
        fun name(id: CentralId) = synchronized(names) { names.getOrPut(id) { "c${names.size + 1}" } }
        val subscribers = MutableStateFlow<Set<CentralId>>(emptySet())
        try {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { peripheral.centrals.collect { line("centrals ${it.size}") } }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peripheral.events.collect { event ->
                    when (event) {
                        is PeripheralEvent.Connected -> line("event Connected ${name(event.central)}")
                        is PeripheralEvent.Disconnected -> line("event Disconnected ${name(event.central)}")
                        is PeripheralEvent.Subscribed -> {
                            line("event Subscribed ${name(event.central)}")
                            if (event.characteristic == tx) subscribers.value = subscribers.value + event.central
                        }
                        is PeripheralEvent.Unsubscribed -> line("event Unsubscribed ${name(event.central)}")
                        else -> line("event ${event::class.java.simpleName}")
                    }
                }
            }
            awaitAdapterReady(peripheral.adapterState)
            peripheral.addService(service)
            peripheral.startAdvertising(AdvertiseRequest(serviceUuids = listOf(service.uuid)))
            line("ready advertising ${service.uuid.value}")
            val two = withTimeoutOrNull(WAIT_SUBSCRIBERS_MS) { subscribers.first { it.size >= 2 } }
            if (two == null) {
                line("subscribers ${subscribers.value.size} after ${WAIT_SUBSCRIBERS_MS / 1000}s (not 2)")
            } else {
                line("subscribers 2 ${two.map(::name)}")
            }
            val result = peripheral.notify(tx, byteArrayOf(0x01))
            line("notify sentTo ${result.sentTo.size} ${result.sentTo.map(::name)} failed ${result.failed.map { (id, f) -> "${name(id)}=${f.code.value}" }}")
            line("centrals now ${peripheral.centrals.value.size}")
            delay(AFTER_NOTIFY_MS)
            line("close")
        } finally {
            peripheral.close()
            scope.cancel()
        }
    }

    private companion object {
        const val TAG = "BlePeripheralMultiTarget"
        const val WAIT_SUBSCRIBERS_MS = 120_000L
        const val AFTER_NOTIFY_MS = 10_000L
    }
}
