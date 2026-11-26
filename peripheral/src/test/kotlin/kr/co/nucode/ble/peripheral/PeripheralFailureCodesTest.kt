package kr.co.nucode.ble.peripheral

import kr.co.nucode.ble.peripheral.internal.PeripheralFailures
import org.junit.Assert.assertEquals
import org.junit.Test

class PeripheralFailureCodesTest {
    /** value class 의 getter 는 이름이 바뀌어(`getNAME-<hash>`) 리플렉션으로 읽는다. */
    private fun constants(): Map<String, String> = PeripheralFailureCodes.javaClass.declaredMethods
        .filter { it.name.startsWith("get") && it.parameterCount == 0 && it.returnType == String::class.java }
        .associate { it.name.removePrefix("get").substringBefore('-') to (it.invoke(PeripheralFailureCodes) as String) }

    @Test
    fun `constant set equals the peripheral contract code set`() {
        val expected = ContractCodes.read("peripheral-failure-codes.json").map { it.code }.toSet()
        assertEquals(15, expected.size)
        assertEquals(expected, constants().keys)
        constants().forEach { (name, value) -> assertEquals(name, value) }
    }

    @Test
    fun `category and retryability table matches both contract files`() {
        val shared = setOf("ADAPTER_UNAVAILABLE", "BLE_UNSUPPORTED", "PERMISSION_DENIED", "PAYLOAD_TOO_LARGE", "OPERATION_TIMEOUT")
        val contract = ContractCodes.read("peripheral-failure-codes.json") +
            ContractCodes.read("failure-codes.json").filter { it.code in shared }
        val expected = contract.associate { it.code to (it.category to it.retryability) }
        val actual = PeripheralFailures.table.mapValues { (_, value) -> value.first to value.second.name }
        assertEquals(expected, actual)
    }
}
