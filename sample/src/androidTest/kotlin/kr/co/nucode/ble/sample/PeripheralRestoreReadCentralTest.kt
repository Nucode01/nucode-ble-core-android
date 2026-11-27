package kr.co.nucode.ble.sample

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kr.co.nucode.ble.android.AndroidBleClientFactory
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.contract.toHex
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * iOS peripheral 의 블루투스 껐다 켜기 뒤 서비스 재등록 확인(coverage `peripheral.adapter-toggle` 의 iOS 몫)에서 쓰는 Android 상대 central.
 * scan → connect(Ready 까지) → lab.tx read → disconnect(Disconnected 까지)를 한 번 하고, 결과를 logcat 태그 [TAG] 에
 * `RESULT|<단계>|<결과>` 로 남긴다. 판정은 하지 않는다(iOS 기록과 함께 본다). 인자 `restoreRead=true` 일 때만 돈다.
 * Android GATT 캐시가 앞 연결의 서비스 목록을 쓸 수 있다. `services` 줄은 그 캐시를 거친 탐색 결과다.
 */
class PeripheralRestoreReadCentralTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 180_000)
    fun readAfterRestore(): Unit = runBlocking {
        assumeTrue(
            "Pass -e restoreRead true to run (central for the iOS adapter-toggle check)",
            InstrumentationRegistry.getArguments().getString("restoreRead") == "true",
        )
        val client = AndroidBleClientFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val central = BleCoreRoleCentral(client, scope)
        val results = DeviceCheckResults(TAG)
        try {
            awaitAdapterReady(client.adapterState)
            val found = results.step("scan") { if (central.scan(DeviceCheckResults.LAB, SCAN_TIMEOUT_MS)) "found" else "none" }
            if (found != "found") return@runBlocking
            results.step("connect") { central.connect(); "ok" } ?: return@runBlocking
            val services = client.session(central.foundId!!).services.value
            results.line("services", if (services.any { it.ref.uuid == DeviceCheckResults.LAB }) "lab seen (${services.size})" else "lab missing (${services.map { it.ref.uuid.value }})")
            results.step("read") { "ok " + central.read(LocalCharacteristicRef(DeviceCheckResults.LAB, DeviceCheckResults.LAB_TX)).toHex() }
            results.step("disconnect") { central.disconnect(); "ok" }
        } finally {
            runCatching { central.finish() }
            scope.cancel()
            client.close()
        }
    }

    private companion object {
        const val TAG = "BlePeripheralRestoreRead"
        const val SCAN_TIMEOUT_MS = 30_000L
    }
}
