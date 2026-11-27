package kr.co.nucode.ble.sample

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kr.co.nucode.ble.BleConfig
import kr.co.nucode.ble.BleLogger
import kr.co.nucode.ble.android.AndroidBleClientFactory
import kr.co.nucode.ble.peripheral.contract.RelayLink
import kr.co.nucode.ble.peripheral.contract.RoleAgent
import org.junit.Rule
import org.junit.Test

/**
 * peripheral 역할 device 실행의 상대 agent(lab/peripheral-role.md). 중계(인자 `relay=<주소>:<포트>`)에 접속해
 * 받은 central 단계를 이 폰의 ble-core central 로 실행한다. 중계가 끊길 때까지 한 프로세스로 살아 있다.
 * 라이브러리 진단은 logcat 태그 `BleContractDiag`.
 */
class PeripheralRoleCounterpartTest {

    @get:Rule
    val permissionRule: GrantPermissionRule = GrantPermissionRule.grant(*peripheralRolePermissions())

    @Test(timeout = 3_600_000)
    fun serve(): Unit = runBlocking {
        val relay = relayArgument()
        val client = AndroidBleClientFactory.create(
            InstrumentationRegistry.getInstrumentation().targetContext,
            BleConfig(logger = BleLogger { record -> Log.i(DIAG_TAG, "diag ${record.severity} ${record.failure} ${record.values}") }),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 중계의 READY 줄이 곧 "단계를 받을 수 있음"이 되게, 어댑터가 Ready 인 뒤에 접속한다.
            awaitAdapterReady(client.adapterState)
            val central = BleCoreRoleCentral(client, scope)
            Log.i(DIAG_TAG, "counterpart connect $relay")
            RoleAgent(RelayLink.open(relay, "counterpart", "android"), central, central::awaitScanWindow).run()
            Log.i(DIAG_TAG, "counterpart relay closed")
        } finally {
            scope.cancel()
            client.close()
        }
    }

    private companion object {
        const val DIAG_TAG = "BleContractDiag"
    }
}
