package kr.co.nucode.ble.peripheral.contract

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.contract.ContractJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 러너가 틀린 기대값과 시간 초과를 FAIL 로 내는지 본다. 계약 폴더 없이 도는 내장 시나리오를 쓴다. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoleEngineTest {
    private val reader = RoleReader(setOf("PAYLOAD_TOO_LARGE", "PERIPHERAL_CLOSED"))
    private val gatt = reader.readGatt(
        ContractJson.parse(
            """
            {"format": 1, "name": "lab",
             "services": {"lab": {"uuid": "c3a70000-5b1e-4f7a-9c2d-37a1b2c3d400"}},
             "characteristics": {
               "lab.tx": {"service": "lab", "uuid": "c3a70001-5b1e-4f7a-9c2d-37a1b2c3d400", "properties": ["read", "notify"], "value": "00"},
               "lab.rx": {"service": "lab", "uuid": "c3a70002-5b1e-4f7a-9c2d-37a1b2c3d400", "properties": ["read", "write"]}}}
            """,
        ),
        "lab",
    )

    private fun scenario(steps: String, expect: String) = reader.readScenario(
        ContractJson.parse("""{"format": 1, "id": "x", "summary": "s", "status": "draft", "runsOn": ["sim"], "gatt": "lab", "steps": $steps, "expect": $expect}"""),
        "x",
        mapOf("lab" to gatt),
    )

    private val writeRead = """
        [{"call": "addService", "service": "lab"},
         {"call": "startAdvertising", "services": ["lab"]},
         {"central": "scan", "service": "lab"},
         {"central": "connect"},
         {"central": "write", "char": "lab.rx", "hex": "0102"},
         {"await": "events", "is": "Write lab.rx 2"},
         {"central": "read", "char": "lab.rx"}]
    """

    @Test
    fun `matching expectations pass and every lane is printed`() = runTest {
        val report = RoleEngine(simTarget()).run(
            scenario(writeRead, """{"result": ["addService lab ok", "startAdvertising ok"], "events": ["Write lab.rx 2", "Read lab.rx"],
                "central": ["scan ok", "connect ok", "write lab.rx ok", "read lab.rx ok 0102"]}"""),
        )
        assertTrue(report.toString(), report.passed)
        val lanes = report.lines().map { it.split('|')[3] }.distinct()
        assertEquals(RoleLanes.ALL + "verdict", lanes)
        assertTrue(report.lines().contains("CONTRACT|android|x|services|{lab}"))
    }

    @Test
    fun `a wrong expected line fails the scenario`() = runTest {
        val report = RoleEngine(simTarget()).run(scenario(writeRead, """{"central": ["scan ok", "connect ok", "write lab.rx ok", "read lab.rx ok 0103"]}"""))
        assertTrue(report.toString(), !report.passed)
        assertTrue(report.lines().last(), report.lines().last().startsWith("CONTRACT|android|x|verdict|FAIL|central 기대"))
    }

    @Test
    fun `an await that never comes true fails the step and skips the rest`() = runTest {
        val report = RoleEngine(simTarget()).run(
            scenario(
                """[{"call": "addService", "service": "lab"}, {"await": "events", "is": "Read lab.tx", "timeoutMs": 1000}, {"call": "removeAllServices"}]""",
                "{}",
            ),
        )
        assertTrue(report.lines().last(), report.lines().last().startsWith("CONTRACT|android|x|verdict|FAIL|steps[1] await events is"))
        assertEquals(listOf("addService lab ok"), report.lanes[RoleLanes.RESULT])
    }

    @Test
    fun `cleanup after the last step is not recorded`() = runTest {
        val report = RoleEngine(simTarget()).run(
            scenario("""[{"call": "addService", "service": "lab"}, {"call": "startAdvertising", "services": ["lab"]}]""", "{}"),
        )
        assertEquals(listOf("Idle", "Advertising"), report.lanes[RoleLanes.ADVERTISING])
        assertEquals(listOf("{}", "{lab}"), report.lanes[RoleLanes.SERVICES])
    }

    @Test
    fun `a cancelled run still closes the peripheral`() = runTest {
        val target = simTarget()
        val run = launch {
            RoleEngine(target).run(
                scenario("""[{"call": "addService", "service": "lab"}, {"await": "events", "is": "Read lab.tx", "timeoutMs": 10000}]""", "{}"),
            )
        }
        advanceTimeBy(1_000)
        run.cancel()
        run.join()
        val code = try {
            target.peripheral.addService(gatt.localService("lab"))
            null
        } catch (e: BleException) {
            e.failure.code
        }
        assertEquals(PeripheralFailureCodes.PERIPHERAL_CLOSED, code)
    }
}
