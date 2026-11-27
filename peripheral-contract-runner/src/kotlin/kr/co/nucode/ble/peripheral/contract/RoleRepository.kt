package kr.co.nucode.ble.peripheral.contract

import kr.co.nucode.ble.contract.ContractFormatException
import kr.co.nucode.ble.contract.ContractJson
import kr.co.nucode.ble.contract.ContractSource

/**
 * contract/peripheral-role/ 를 읽는다. [source] 의 경로는 contract/ 기준이다.
 * 한 파일이라도 형식에 어긋나면 [ContractFormatException] 이고, 메시지 앞에 파일 경로가 붙는다.
 */
internal class RoleRepository(private val source: ContractSource) {

    /** 기대값에 쓸 수 있는 실패 코드: core 와 peripheral 실패 코드 파일의 합. */
    val failureCodes: Set<String> by lazy {
        FAILURE_CODE_FILES.flatMapTo(mutableSetOf()) { path ->
            val doc = ContractJson.parse(source.read(path)) as Map<*, *>
            (doc["codes"] as List<*>).map { (it as Map<*, *>)["code"] as String }
        }
    }

    val reader: RoleReader by lazy { RoleReader(failureCodes) }

    val gatts: Map<String, RoleGatt> by lazy {
        jsonFiles("$ROOT/gatt").associateWith { name ->
            wrap("$ROOT/gatt/$name.json") { reader.readGatt(ContractJson.parse(source.read("$ROOT/gatt/$name.json")), name) }
        }
    }

    /** gatt 파일 JSON 그대로. device 실행의 `prepare` 가 상대 agent 에게 싣는다. */
    fun gattDoc(name: String): Map<*, *> = ContractJson.parse(source.read("$ROOT/gatt/$name.json")) as Map<*, *>

    /** 중계 메시지 읽기 규칙 사례(`format-tests/relay-cases.json`). `line` 이 있으면 그 줄을, 없으면 `message` 를 JSON 한 줄로 쓴 것을 읽는다. */
    fun relayCases(): List<RelayCase> {
        val doc = ContractJson.parse(source.read("$ROOT/format-tests/relay-cases.json")) as Map<*, *>
        return (doc["cases"] as List<*>).map { it as Map<*, *> }.map { case ->
            val line = case["line"] as String? ?: RelayMessage.encode(case["message"])
            RelayCase(case["note"] as String, case["from"] as String, case["valid"] as Boolean, line)
        }
    }

    val scenarioNames: List<String> by lazy { jsonFiles("$ROOT/scenarios") }

    fun scenario(name: String): RoleScenario =
        wrap("$ROOT/scenarios/$name.json") { reader.readScenario(ContractJson.parse(source.read("$ROOT/scenarios/$name.json")), name, gatts) }

    /** 읽기 규칙 사례. scenarioCases 는 이 폴더의 서비스 정의로 읽고 id 는 "x", gattCases 의 파일 이름은 "g" 다. */
    fun loadCases(): List<LoadCase> {
        val doc = ContractJson.parse(source.read("$ROOT/format-tests/load-cases.json")) as Map<*, *>
        fun cases(key: String, item: String) = (doc[key] as List<*>).map { it as Map<*, *> }.map { case ->
            LoadCase(key, case["note"] as String, case["valid"] as Boolean, item, case[item])
        }
        return cases("scenarioCases", "scenario") + cases("gattCases", "gatt")
    }

    /** 사례 하나를 파일과 같은 검사로 읽은 오류 목록. */
    fun errorsOf(case: LoadCase): List<String> = when (case.item) {
        "scenario" -> reader.checkScenario(case.doc, "x", gatts)
        else -> reader.checkGatt(case.doc, "g")
    }

    private fun jsonFiles(dir: String): List<String> =
        source.list(dir).filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.sorted()

    private inline fun <T> wrap(path: String, block: () -> T): T = try {
        block()
    } catch (e: ContractFormatException) {
        throw ContractFormatException("$path: ${e.message}")
    }

    class RelayCase(val note: String, val from: String, val valid: Boolean, val line: String)

    class LoadCase(val group: String, val note: String, val valid: Boolean, val item: String, val doc: Any?)

    private companion object {
        const val ROOT = "peripheral-role"
        val FAILURE_CODE_FILES = listOf("failure-codes.json", "peripheral-failure-codes.json")
    }
}
