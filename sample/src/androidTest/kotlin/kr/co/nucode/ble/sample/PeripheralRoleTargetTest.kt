package kr.co.nucode.ble.sample

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.contract.ContractSource
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.android.AndroidBlePeripheralFactory
import kr.co.nucode.ble.peripheral.contract.RelayLink
import kr.co.nucode.ble.peripheral.contract.RemoteCentral
import kr.co.nucode.ble.peripheral.contract.RoleEngine
import kr.co.nucode.ble.peripheral.contract.RoleRepository
import kr.co.nucode.ble.peripheral.contract.RoleTarget
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * peripheral 역할 device 실행의 시험 대상(lab/peripheral-role.md). 이 폰의 peripheral 을 시나리오대로 부르고,
 * 상대 central 은 중계(인자 `relay=<주소>:<포트>`) 건너 반대편 폰의 상대 agent 다.
 * `runsOn` 에 device 가 있고 `platforms` 에 android 가 있는 시나리오를 이름 차례로 돈다. 기록 줄은 logcat 태그 [TAG].
 * 중계가 끊기면 그 시나리오를 실패로 남기고 멈춘다. 고르기: 인자 `roleScenarios=<id>,<id>`.
 */
class PeripheralRoleTargetTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 1_800_000)
    fun scenarios(): Unit = runBlocking {
        val relay = relayArgument()
        val only = InstrumentationRegistry.getArguments().getString(ARG_ONLY)?.split(',')?.map(String::trim)?.toSet()
        val repo = roleRepository()
        val names = repo.scenarioNames.filter { name ->
            val s = repo.scenario(name)
            "device" in s.runsOn && "android" in s.platforms && (only == null || name in only)
        }
        assumeTrue("돌릴 시나리오 없음", names.isNotEmpty())

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val remote = RemoteCentral(RelayLink.open(relay, "target", "android"), scope)
        val failed = mutableListOf<String>()
        var relayLost = false
        val links = LeftoverLinks(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            for (name in names) {
                val scenario = repo.scenario(name)
                links.awaitGone(name)
                Log.i(DIAG_TAG, "scenario start $name")
                val report = try {
                    remote.prepare(scenario.id, scenario.gatt, repo.gattDoc(scenario.gatt.name))
                    val peripheral = AndroidBlePeripheralFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
                    try {
                        awaitAdapterReady(peripheral.adapterState)
                    } catch (e: Exception) {
                        // 엔진이 닫기 전이라 여기서 닫는다. 닫지 않으면 모듈 스레드와 어댑터 리시버가 남는다.
                        peripheral.close()
                        throw e
                    }
                    RoleEngine(DeviceRoleTarget(peripheral, remote)).run(scenario)
                } catch (e: Exception) {
                    Log.i(TAG, "CONTRACT|android|$name|verdict|FAIL|러너 오류 ${e::class.java.simpleName}: ${e.message}")
                    failed += name
                    relayLost = remote.closed
                    if (relayLost) break else continue
                }
                report.lines().forEach { Log.i(TAG, it) }
                if (!report.passed) failed += name
                relayLost = remote.closed
                if (relayLost) break
            }
        } finally {
            remote.close()
            scope.cancel()
        }
        assertTrue("실패 ${failed.size}/${names.size}: $failed" + if (relayLost) " (중계 끊김, 남은 시나리오 안 돎)" else "", failed.isEmpty())
    }

    /**
     * 앞 시나리오의 상대 central 링크를 내리고 끝날 때까지 기다린다. iOS 는 cancelPeripheralConnection 뒤에도 ACL 을 남기고
     * 그 링크를 내릴 공개 방법이 없다. 남은 링크 위에서 다음 연결이 LINK_TIMEOUT 으로 막혔다(두 폰 2회차 gatt-notify-too-large).
     * 모듈의 close 는 링크를 끊지 않으므로(공개 동작) 러너가 임시 GATT 서버로 cancelConnection 을 부른다.
     * 실행 시작 때 이미 연결돼 있던 기기(시계 등)는 [baseline] 으로 빼서 건드리지 않는다.
     */
    private class LeftoverLinks(private val context: Context) {
        private val manager = context.getSystemService(BluetoothManager::class.java)
        private val baseline = connected()

        suspend fun awaitGone(next: String) {
            val start = SystemClock.elapsedRealtime()
            val leftover = connected() - baseline
            if (leftover.isNotEmpty()) cancel(leftover)
            val gone = withTimeoutOrNull(LINK_GONE_TIMEOUT_MS) {
                while ((connected() - baseline).isNotEmpty()) delay(LINK_POLL_MS)
                true
            } ?: false
            val waited = SystemClock.elapsedRealtime() - start
            if (!gone) {
                Log.i(DIAG_TAG, "link settle before $next: ${waited}ms 상한 초과, 남은 기기 ${connected() - baseline}")
            } else if (waited >= LINK_POLL_MS) {
                Log.i(DIAG_TAG, "link settle before $next: ${waited}ms")
            }
        }

        @SuppressLint("MissingPermission")
        private fun cancel(addresses: Set<String>) {
            val adapter = manager?.adapter ?: return
            val server = runCatching { manager.openGattServer(context, object : BluetoothGattServerCallback() {}) }.getOrNull() ?: return
            try {
                addresses.forEach { runCatching { server.cancelConnection(adapter.getRemoteDevice(it)) } }
                Log.i(DIAG_TAG, "link cancel $addresses")
            } finally {
                runCatching { server.close() }
            }
        }

        /** GATT 서버 · 클라이언트 쪽에 연결된 기기 주소. 권한은 GrantPermissionRule 이 준다. */
        @SuppressLint("MissingPermission")
        private fun connected(): Set<String> =
            listOf(BluetoothProfile.GATT_SERVER, BluetoothProfile.GATT).flatMapTo(mutableSetOf()) { profile ->
                manager?.getConnectedDevices(profile).orEmpty().map { it.address }
            }
    }

    private class DeviceRoleTarget(override val peripheral: BlePeripheral, override val central: RemoteCentral) : RoleTarget {
        override val platform = "android"
    }

    companion object {
        const val TAG = "BleContract"
        const val DIAG_TAG = "BleContractDiag"
        private const val ARG_ONLY = "roleScenarios"

        /** 1회차 실측에서 남은 링크는 다음 connect 안(6초)에 끝났다. 상한을 넘기면 진단 줄만 남기고 진행한다. */
        private const val LINK_GONE_TIMEOUT_MS = 15_000L
        private const val LINK_POLL_MS = 200L
    }
}

/** 계측 인자 `relay`. 없으면 이 시험은 건너뛴다(일반 connectedDebugAndroidTest 가 중계를 기다리며 멈추지 않게). */
internal fun relayArgument(): String {
    val relay = InstrumentationRegistry.getArguments().getString("relay")
    assumeTrue("Pass -e relay <host>:<port> to run the peripheral-role device runner", relay != null)
    return relay!!
}

/** 어댑터가 Ready 가 될 때까지 5초 기다린다. 쓸 수 없는 상태면 실패한다. */
internal suspend fun awaitAdapterReady(adapterState: StateFlow<AdapterState>) {
    withTimeout(5_000) {
        adapterState.first { state ->
            when (state) {
                AdapterState.Ready -> true
                AdapterState.Resetting, AdapterState.Unknown -> false
                else -> error("Bluetooth 를 쓸 수 없다: $state")
            }
        }
    }
}

internal fun roleRepository(): RoleRepository {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    return RoleRepository(object : ContractSource {
        override fun list(dir: String): List<String> = assets.list(dir)?.toList().orEmpty()
        override fun read(path: String): String = assets.open(path).bufferedReader().use { it.readText() }
    })
}

internal fun peripheralRolePermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
} else {
    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
}
