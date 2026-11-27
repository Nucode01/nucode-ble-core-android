package kr.co.nucode.ble.sample

import android.Manifest
import android.os.Build
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        try {
            for (name in names) {
                val scenario = repo.scenario(name)
                Log.i(DIAG_TAG, "scenario start $name")
                val report = try {
                    remote.prepare(scenario.id, scenario.gatt, repo.gattDoc(scenario.gatt.name))
                    val peripheral = AndroidBlePeripheralFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
                    awaitAdapterReady(peripheral.adapterState)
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

    private class DeviceRoleTarget(override val peripheral: BlePeripheral, override val central: RemoteCentral) : RoleTarget {
        override val platform = "android"
    }

    companion object {
        const val TAG = "BleContract"
        const val DIAG_TAG = "BleContractDiag"
        private const val ARG_ONLY = "roleScenarios"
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
