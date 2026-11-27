package kr.co.nucode.ble.sample

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.android.AndroidBleClientFactory
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.contract.RoleCentralFailure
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
        fun result(step: String, value: String) = Log.i(TAG, "RESULT|$step|$value")
        try {
            awaitAdapterReady(client.adapterState)
            val found = step("scan", ::result) { if (central.scan(LAB, SCAN_TIMEOUT_MS)) "found" else "none" }
            if (found != "found") return@runBlocking
            step("connect", ::result) { central.connect(); "ok" } ?: return@runBlocking
            val services = client.session(central.foundId!!).services.value
            result("services", if (services.any { it.ref.uuid == LAB }) "lab seen (${services.size})" else "lab missing (${services.map { it.ref.uuid.value }})")
            step("read", ::result) { "ok " + central.read(LocalCharacteristicRef(LAB, LAB_TX)).toHex() }
            step("disconnect", ::result) { central.disconnect(); "ok" }
        } finally {
            runCatching { central.finish() }
            scope.cancel()
            client.close()
        }
    }

    /** 단계 하나. 성공이면 결과 문자열, core 실패면 `fail <코드>` 를 남기고 null, 그 밖의 오류는 `error <설명>` 을 남기고 null. */
    private suspend fun step(name: String, result: (String, String) -> Unit, block: suspend () -> String): String? = try {
        block().also { result(name, it) }
    } catch (e: RoleCentralFailure) {
        result(name, "fail ${e.code}")
        null
    } catch (e: IllegalStateException) {
        result(name, "error ${e.message}")
        null
    }

    private companion object {
        const val TAG = "BlePeripheralRestoreRead"
        const val SCAN_TIMEOUT_MS = 30_000L
        val LAB = BleUuid(UUID.fromString("c3a70000-5b1e-4f7a-9c2d-37a1b2c3d400"))
        val LAB_TX = BleUuid(UUID.fromString("c3a70001-5b1e-4f7a-9c2d-37a1b2c3d400"))
    }
}
