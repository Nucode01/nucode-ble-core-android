package kr.co.nucode.ble.peripheral.contract

import kr.co.nucode.ble.contract.ContractJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 중계 메시지 사례(contract/peripheral-role/format-tests/relay-cases.json)를 원격 central · 상대 agent 와 같은 규칙으로 읽는다. */
class RelayCasesTest {

    @Before
    fun setUp() = RoleFiles.assumeAvailable()

    @Test
    fun `every relay case is accepted or rejected as its valid says`() {
        val cases = RoleFiles.repository.relayCases()
        assertTrue("사례가 너무 적다: ${cases.size}", listOf("hello", "target", "counterpart").all { from -> cases.count { it.from == from } >= 5 })
        val wrong = cases.withIndex().mapNotNull { (i, case) ->
            val why = try {
                val msg = RelayMessage.parse(case.line)
                when (case.from) {
                    "hello" -> RelayMessage.checkHello(msg)
                    "target" -> RelayMessage.checkFromTarget(msg)
                    "counterpart" -> RelayMessage.checkFromCounterpart(msg)
                    else -> error("모르는 from ${case.from}")
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: Exception) {
                "읽지 못함: ${e.message}"
            }
            if ((why == null) == case.valid) null else "[$i] ${case.from} (${case.note}): valid=${case.valid} 결과 ${why ?: "받아들임"}"
        }
        assertTrue("어긋난 사례 ${wrong.size}건:\n${wrong.joinToString("\n")}", wrong.isEmpty())
    }

    @Test
    fun `encoded messages read back to the same value`() {
        val messages = RoleFiles.repository.relayCases().mapNotNull { runCatching { ContractJson.parse(it.line) }.getOrNull() } +
            listOf(mapOf("s" to "따옴표\" 역빗금\\ 줄\n 탭\t 제어\u0001", "n" to null, "l" to listOf(1L, true, "x")))
        messages.forEach { assertEquals(it, ContractJson.parse(RelayMessage.encode(it))) }
    }

    @Test
    fun `every gatt file survives the prepare round trip`() {
        val repo = RoleFiles.repository
        repo.gatts.keys.forEach { name ->
            val doc = repo.gattDoc(name)
            val back = ContractJson.parse(RelayMessage.encode(doc)) as Map<*, *>
            assertEquals(doc, back)
            assertEquals(null, RelayMessage.checkFromTarget(mapOf("op" to "prepare", "seq" to 1L, "scenario" to "x", "gatt" to back)))
            repo.reader.readGatt(back, back["name"] as String)
        }
    }
}
