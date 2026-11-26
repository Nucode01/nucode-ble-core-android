package kr.co.nucode.ble.peripheral

import java.io.File
import org.junit.Assume.assumeTrue

/** 루트 저장소 contract/ 의 실패 코드 파일을 읽는다. 계약 폴더가 없는 미러 CI 에서는 시험을 건너뛴다. */
internal object ContractCodes {
    class Entry(val code: String, val category: String, val retryability: String)

    private val dir = File(System.getProperty("ble.contract.dir") ?: "../../contract")

    fun read(name: String): List<Entry> {
        val file = File(dir, name)
        if (System.getProperty("ble.contract.required") == "true") check(file.isFile) { "missing ${file.path}" }
        assumeTrue("contract file absent: ${file.path}", file.isFile)
        val codes = file.readText().substringAfter("\"codes\"")
        return Regex("\\{[^{}]*\\}").findAll(codes).map { match ->
            fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(match.value)!!.groupValues[1]
            Entry(field("code"), field("category"), field("retryability"))
        }.toList()
    }
}
