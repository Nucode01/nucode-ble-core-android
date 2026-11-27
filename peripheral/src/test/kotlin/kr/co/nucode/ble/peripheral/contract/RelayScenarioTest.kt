package kr.co.nucode.ble.peripheral.contract

import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * sim 시나리오를 device 경로로 돌린다: 엔진 → 원격 central → TCP 중계 → 상대 agent → 가짜 central.
 * 결과는 가짜 central 을 바로 넣은 [RoleScenarioSimTest] 와 같아야 한다. 소켓이 끼므로 가상 시간이 아니라 실제 시간이다.
 */
@RunWith(Parameterized::class)
class RelayScenarioTest(private val name: String) {

    @Before
    fun setUp() = RoleFiles.assumeAvailable()

    @Test(timeout = 60_000)
    fun scenario() = runBlocking {
        val repo = RoleFiles.repository
        val scenario = repo.scenario(name)
        assumeTrue("sim 대상 아님", "sim" in scenario.runsOn && "android" in scenario.platforms)
        val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = TestRelay()
        val agentEnd = java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            val parts = SimParts(thread)
            val agentLink = RelayLink.open(relay.address, "counterpart", "android")
            scope.launch {
                try {
                    RoleAgent(agentLink, parts.central).run()
                    agentEnd += "returned"
                } catch (e: Throwable) {
                    agentEnd += "${e::class.java.simpleName}: ${e.message}"
                    throw e
                }
            }
            val remote = RemoteCentral(RelayLink.open(relay.address, "target", "android"), scope)
            try {
                remote.prepare(scenario.id, scenario.gatt, repo.gattDoc(scenario.gatt.name))
            } catch (e: RelayFailure) {
                throw AssertionError("prepare 실패 ${e.message}; 중계 위반 ${relay.violations}; 넘긴 줄 ${relay.lines.map { it.first + " " + it.second.take(80) }}; agent ${agentEnd.joinToString()}", e)
            }
            val report = RoleEngine(parts.target(remote)).run(scenario)
            println(report)
            assertTrue(report.toString(), report.passed)
            assertEquals(emptyList<String>(), relay.violations)
            assertTrue("정리 단계는 finish 로 보낸다", relay.lines.any { it.first == "target" && "\"finish\"" in it.second })
            remote.close()
        } finally {
            relay.close()
            scope.cancel()
            thread.close()
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun scenarios(): List<String> = RoleFiles.scenarioNames()
    }
}
