package kr.co.nucode.ble.sample

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.CharacteristicRef
import kr.co.nucode.ble.ServiceRef
import kr.co.nucode.ble.android.AndroidBleClientFactory
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.contract.toHex
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * 여러 central 동시 연결 확인의 Android central(상대는 iOS 대상, 두 번째 central 은 Mac). ble-core 로 scan → connect(Ready) →
 * lab.tx subscribe 를 하고, 알림을 최대 120초 기다려 받은 값을 남긴 뒤 disconnect 한다.
 * 결과 줄은 logcat 태그 [TAG] 의 `RESULT|<단계>|…`. 인자 `multiCentral=true` 일 때만 돈다.
 */
class PeripheralMultiCentralCentralTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 300_000)
    fun subscribeAndReceive(): Unit = runBlocking {
        assumeTrue("Pass -e multiCentral true to run (central for the multi-central check)", InstrumentationRegistry.getArguments().getString("multiCentral") == "true")
        val results = DeviceCheckResults(TAG)
        val client = AndroidBleClientFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val central = BleCoreRoleCentral(client, scope)
        try {
            awaitAdapterReady(client.adapterState)
            val found = results.step("scan") { if (central.scan(DeviceCheckResults.LAB, SCAN_TIMEOUT_MS)) "found" else "none" }
            if (found != "found") return@runBlocking
            results.step("connect") { central.connect(); "ok" } ?: return@runBlocking
            // 값이 필요해 ble-core 알림 흐름을 직접 받는다. subscribe 전에 받기 시작해야 첫 알림을 놓치지 않는다.
            val first = CompletableDeferred<ByteArray>()
            val session = client.session(central.foundId!!)
            val ref = CharacteristicRef(ServiceRef(DeviceCheckResults.LAB), DeviceCheckResults.LAB_TX)
            scope.launch(start = CoroutineStart.UNDISPATCHED) { first.complete(session.notifications(ref).first()) }
            results.step("subscribe") { central.subscribe(LocalCharacteristicRef(DeviceCheckResults.LAB, DeviceCheckResults.LAB_TX)); "ok" } ?: return@runBlocking
            val value = withTimeoutOrNull(NOTIFY_TIMEOUT_MS) { first.await() }
            results.line("notify", value?.let { "received ${it.toHex()}" } ?: "none after ${NOTIFY_TIMEOUT_MS / 1000}s")
            results.step("disconnect") { central.disconnect(); "ok" }
        } finally {
            runCatching { central.finish() }
            scope.cancel()
            client.close()
        }
    }

    private companion object {
        const val TAG = "BlePeripheralMultiCentral"
        const val SCAN_TIMEOUT_MS = 30_000L
        const val NOTIFY_TIMEOUT_MS = 120_000L
    }
}
