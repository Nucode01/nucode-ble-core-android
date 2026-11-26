package kr.co.nucode.ble.peripheral.contract

import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 읽기 규칙 사례(contract/peripheral-role/format-tests/load-cases.json)를 시나리오 파일과 같은 검사로 읽는다. */
class RoleLoadCasesTest {

    @Before
    fun setUp() = RoleFiles.assumeAvailable()

    @Test
    fun `every load case is accepted or rejected as its valid says`() {
        val repo = RoleFiles.repository
        val cases = repo.loadCases()
        assertTrue("사례가 너무 적다: ${cases.size}", cases.count { it.item == "scenario" } > 10 && cases.count { it.item == "gatt" } > 10)
        val wrong = cases.withIndex().mapNotNull { (i, case) ->
            val errors = repo.errorsOf(case)
            if (errors.isEmpty() == case.valid) null else "${case.group}[$i] (${case.note}): valid=${case.valid} 결과 ${errors.ifEmpty { "받아들임" }}"
        }
        assertTrue("어긋난 사례 ${wrong.size}건:\n${wrong.joinToString("\n")}", wrong.isEmpty())
    }

    @Test
    fun `every scenario and gatt file in the folder reads`() {
        val repo = RoleFiles.repository
        assertTrue(repo.gatts.isNotEmpty())
        assertTrue(repo.scenarioNames.isNotEmpty())
        repo.scenarioNames.forEach(repo::scenario)
    }
}
