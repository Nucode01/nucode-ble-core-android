package kr.co.nucode.ble.peripheral

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * add-on 모듈 의존 규칙(요청서 §4.1).
 * - peripheral 은 core 의 공개 패키지(`kr.co.nucode.ble` 정확히)만 쓴다. core 내부 코드는 열지 않았다(peripheral-module.md D2).
 * - core 는 peripheral 을 참조하지 않는다.
 * - `android.bluetooth` 는 드라이버(`internal.platform.android`)에만 있다. 공개 패키지와 판단 코드는 플랫폼 타입을 모른다.
 * - 드라이버는 조립(`peripheral.android`)만 만든다.
 */
class ModuleDependencyRulesTest {
    private val peripheralSources = File("src/main/kotlin").sources()
    private val coreSources = File("../core/src/main/kotlin").sources()

    private fun File.sources(): Map<String, String> =
        walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.path to it.readText().withoutComments() }

    /** 주석과 문자열 리터럴 내용을 지운다. 실패 값의 domain 문자열("android.bluetooth...")은 참조가 아니다. */
    private fun String.withoutComments(): String =
        replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("\"(?:\\\\.|[^\"\\\\])*\""), "\"\"")
            .lines().joinToString("\n") { it.substringBefore("//") }

    private fun refs(code: String): List<String> =
        Regex("\\b(kr\\.co\\.nucode\\.ble(?:\\.[A-Za-z0-9_]+)+|android\\.bluetooth(?:\\.[A-Za-z0-9_]+)*)").findAll(code).map { it.value }.toList()

    @Test
    fun `peripheral uses only the public core package`() {
        assertTrue("검사 대상 파일이 없다", peripheralSources.isNotEmpty())
        val violations = peripheralSources.flatMap { (path, code) ->
            refs(code).filter { ref ->
                ref.startsWith("kr.co.nucode.ble.") && !ref.startsWith("kr.co.nucode.ble.peripheral") &&
                    !Regex("^kr\\.co\\.nucode\\.ble\\.[A-Z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*$").matches(ref)
            }.map { "$path → $it" }
        }
        assertTrue("core 공개 패키지 밖 참조 ${violations.size}건:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `core does not reference peripheral`() {
        assertTrue("core 소스를 찾지 못했다", coreSources.isNotEmpty())
        val violations = coreSources.filter { (_, code) -> code.contains("kr.co.nucode.ble.peripheral") }.keys
        assertTrue("core 가 peripheral 을 참조한다:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `android bluetooth types stay in the driver package`() {
        val violations = peripheralSources.filter { (path, code) ->
            !path.contains("/internal/platform/android/") && refs(code).any { it.startsWith("android.bluetooth") }
        }.keys
        assertTrue("드라이버 밖의 android.bluetooth 참조:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `only the factory constructs drivers`() {
        val drivers = peripheralSources.filterKeys { it.contains("/internal/platform/android/") }
            .flatMap { (_, code) -> Regex("^internal class ([A-Za-z0-9_]+)", RegexOption.MULTILINE).findAll(code).map { it.groupValues[1] } }
        assertTrue("드라이버 class 가 없다", drivers.isNotEmpty())
        val violations = peripheralSources.filter { (path, code) ->
            !path.contains("/internal/platform/android/") && !path.contains("/peripheral/android/") &&
                drivers.any { Regex("\\b$it\\(").containsMatchIn(code) }
        }.keys
        assertTrue("조립 밖에서 드라이버를 만든다:\n${violations.joinToString("\n")}", violations.isEmpty())
    }
}
