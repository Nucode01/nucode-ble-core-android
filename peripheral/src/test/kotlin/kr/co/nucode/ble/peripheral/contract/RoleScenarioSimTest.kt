package kr.co.nucode.ble.peripheral.contract

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.BlePeripheralConfig
import kr.co.nucode.ble.peripheral.internal.FakeAdapterPort
import kr.co.nucode.ble.peripheral.internal.PeripheralRuntime
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * contract/peripheral-role/scenarios 중 `runsOn: sim`, `platforms: android` 인 것을 가짜 플랫폼 위에서 돌린다.
 * `CONTRACT|…` 줄은 표준 출력에 남긴다.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class RoleScenarioSimTest(private val name: String) {

    @Before
    fun setUp() = RoleFiles.assumeAvailable()

    @Test
    fun scenario() = runTest {
        val scenario = RoleFiles.repository.scenario(name)
        assumeTrue("sim 대상 아님", "sim" in scenario.runsOn && "android" in scenario.platforms)
        val report = RoleEngine(simTarget()).run(scenario)
        println(report)
        assertTrue(report.toString(), report.passed)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun scenarios(): List<String> = RoleFiles.scenarioNames()
    }
}

/** 가상 시간 위의 모듈 + 가짜 플랫폼 + 가짜 central. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.simTarget(): RoleTarget = SimParts(StandardTestDispatcher(testScheduler)).let { it.target(it.central) }

/** 모듈과 가짜 플랫폼 한 벌. [central] 은 상대 central 노릇을 하는 가짜이고, 중계 시험은 이것을 상대 agent 뒤에 둔다. */
internal class SimParts(dispatcher: CoroutineDispatcher?) {
    private val advertiser = SimAdvertiser()
    private val server = SimServer()
    val runtime = PeripheralRuntime(
        config = BlePeripheralConfig(),
        adapterPort = FakeAdapterPort(),
        advertiserPort = advertiser,
        serverPort = server,
        dispatcher = dispatcher,
    )
    val central = SimCentral(advertiser, server)

    fun target(central: RoleCentral): RoleTarget = object : RoleTarget {
        override val platform = "android"
        override val peripheral: BlePeripheral = runtime
        override val central: RoleCentral = central
    }
}
