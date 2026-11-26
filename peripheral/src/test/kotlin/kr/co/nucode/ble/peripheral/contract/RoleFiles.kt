package kr.co.nucode.ble.peripheral.contract

import java.io.File
import kr.co.nucode.ble.contract.ContractSource
import org.junit.Assume.assumeTrue

/**
 * JVM 테스트가 contract/ 를 찾는 곳. Gradle 이 `ble.contract.dir` 을 넘긴다(peripheral/build.gradle.kts).
 * `-PbleContractDir` 로 준 폴더가 없으면 실패하고, 기본 경로(../contract)에 없으면 건너뛴다(android 저장소만 받은 미러 CI).
 */
internal object RoleFiles {
    private val dir: File? = System.getProperty("ble.contract.dir")?.let(::File)
    private val required: Boolean = System.getProperty("ble.contract.required") == "true"

    private val available: Boolean get() = dir?.isDirectory == true

    val repository: RoleRepository by lazy {
        check(available) { "contract 폴더가 없다: $dir" }
        RoleRepository(object : ContractSource {
            override fun list(dir: String): List<String> =
                File(this@RoleFiles.dir, dir).listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()

            override fun read(path: String): String = File(this@RoleFiles.dir, path).readText()
        })
    }

    fun assumeAvailable() {
        if (required) check(available) { "-PbleContractDir 로 준 contract 폴더가 없다: $dir" }
        assumeTrue("contract 폴더 없음($dir)", available)
    }

    /** Parameterized 목록용. 폴더가 없으면 빈 목록(테스트는 [assumeAvailable] 가 판정). */
    fun scenarioNames(): List<String> {
        if (required) check(available) { "-PbleContractDir 로 준 contract 폴더가 없다: $dir" }
        return if (available) repository.scenarioNames else emptyList()
    }
}
