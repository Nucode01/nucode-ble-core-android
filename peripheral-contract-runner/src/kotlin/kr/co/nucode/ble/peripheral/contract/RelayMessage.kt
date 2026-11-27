package kr.co.nucode.ble.peripheral.contract

import kr.co.nucode.ble.contract.ContractFormatException
import kr.co.nucode.ble.contract.ContractJson

/**
 * device 실행 중계 메시지(루트 저장소 lab/peripheral-role.md §중계 메시지, `format` 1).
 * 읽기 규칙은 중계 `lab/peripheral_relay.py` 의 `check_*` 와 하나하나 같다. 두 구현은 `format-tests/relay-cases.json` 으로 시험한다.
 */
internal object RelayMessage {
    const val FORMAT = 1L
    val ROLES = setOf("target", "counterpart")
    val PLATFORMS = setOf("android", "ios")
    private val CENTRAL_STEPS = setOf("scan", "connect", "disconnect", "read", "write", "subscribe", "unsubscribe")
    private val HEX = Regex("^(?:[0-9A-F]{2})*$")
    private val CODE = Regex("^[A-Z][A-Z0-9_]*$")

    /** 한 줄 → JSON 객체. JSON 객체가 아니면 [ContractFormatException]. */
    fun parse(line: String): Map<*, *> =
        ContractJson.parse(line) as? Map<*, *> ?: throw ContractFormatException("JSON 객체가 아님")

    /** 접속 첫 줄. 어긋나면 이유, 맞으면 null. */
    fun checkHello(msg: Map<*, *>): String? = rule {
        keys(msg, listOf("hello", "platform", "format"))
        need(msg["hello"] in ROLES, "hello 는 $ROLES 중 하나")
        need(msg["platform"] in PLATFORMS, "platform 은 $PLATFORMS 중 하나")
        need(msg["format"] == FORMAT, "format 은 $FORMAT")
    }

    /** 대상 → 상대. */
    fun checkFromTarget(msg: Map<*, *>): String? = rule {
        need("op" in msg, "op 가 없음")
        when (val op = msg["op"]) {
            "prepare" -> {
                keys(msg, listOf("op", "seq", "scenario", "gatt"))
                need((msg["scenario"] as? String)?.isNotEmpty() == true, "scenario 는 빈 문자열이 아닌 문자열")
                need((msg["gatt"] as? Map<*, *>)?.get("name") is String, "gatt 는 name 이 있는 gatt 파일 객체")
            }
            "perform" -> {
                keys(msg, listOf("op", "seq", "step"))
                need((msg["step"] as? Map<*, *>)?.get("central") in CENTRAL_STEPS, "step 은 central 단계 객체")
            }
            "finish" -> keys(msg, listOf("op", "seq"))
            else -> need(false, "모르는 op $op")
        }
        seq(msg)
    }

    /** 상대 → 대상. */
    fun checkFromCounterpart(msg: Map<*, *>): String? = rule {
        if ("ev" in msg) {
            keys(msg, listOf("ev", "char"), listOf("hex"))
            need(msg["ev"] == "notify", "모르는 ev ${msg["ev"]}")
            need((msg["char"] as? String)?.isNotEmpty() == true, "char 는 빈 문자열이 아닌 문자열")
            hex(msg)
            return@rule
        }
        need("re" in msg, "re 도 ev 도 없음")
        val re = msg["re"]
        need(re in setOf("prepare", "perform", "finish"), "모르는 re $re")
        keys(msg, listOf("re", "seq", "ok"), listOf("hex", "found", "code", "error"))
        seq(msg)
        need(msg["ok"] is Boolean, "ok 는 true 또는 false")
        if (msg["ok"] == true) {
            need("code" !in msg && "error" !in msg, "ok true 에 code · error 가 있음")
            if (re == "perform") {
                need(!("hex" in msg && "found" in msg), "hex 와 found 를 함께 줌")
                if ("found" in msg) need(msg["found"] is Boolean, "found 는 true 또는 false")
                hex(msg)
            } else {
                need("hex" !in msg && "found" !in msg, "$re 응답에 hex · found 가 있음")
            }
        } else {
            need("hex" !in msg && "found" !in msg, "ok false 에 hex · found 가 있음")
            need(("code" in msg) != ("error" in msg), "ok false 는 code 와 error 중 정확히 하나")
            if ("code" in msg) {
                need(re == "perform", "code 는 perform 응답에만")
                need((msg["code"] as? String)?.let(CODE::matches) == true, "code 는 core 실패 코드 모양")
            } else {
                need((msg["error"] as? String)?.isNotEmpty() == true, "error 는 빈 문자열이 아닌 문자열")
            }
        }
    }

    /** JSON 한 줄로 쓴다. 메시지에 쓰는 값(객체, 배열, 문자열, 정수, 참거짓, null)만 받는다. */
    fun encode(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, v: Any?) {
        when (v) {
            null -> out.append("null")
            is Boolean, is Int, is Long -> out.append(v.toString())
            is String -> {
                out.append('"')
                for (c in v) {
                    when {
                        c == '"' -> out.append("\\\"")
                        c == '\\' -> out.append("\\\\")
                        c == '\n' -> out.append("\\n")
                        c == '\r' -> out.append("\\r")
                        c == '\t' -> out.append("\\t")
                        c < ' ' -> out.append("\\u%04x".format(c.code))
                        else -> out.append(c)
                    }
                }
                out.append('"')
            }
            is Map<*, *> -> {
                out.append('{')
                v.entries.forEachIndexed { i, (k, value) ->
                    if (i > 0) out.append(", ")
                    write(out, k as String)
                    out.append(": ")
                    write(out, value)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                v.forEachIndexed { i, value ->
                    if (i > 0) out.append(", ")
                    write(out, value)
                }
                out.append(']')
            }
            // gatt 파일에는 소수가 없다. 소수를 받으면 형식이 넓어진 것이므로 조용히 바꾸지 않는다.
            else -> throw IllegalArgumentException("중계 메시지에 쓸 수 없는 값 ${v::class.java.simpleName}")
        }
    }

    private class Broken(why: String) : Exception(why)

    private inline fun rule(block: () -> Unit): String? = try {
        block()
        null
    } catch (e: Broken) {
        e.message
    }

    private fun need(cond: Boolean, why: String) {
        if (!cond) throw Broken(why)
    }

    private fun keys(msg: Map<*, *>, required: List<String>, optional: List<String> = emptyList()) {
        val missing = required.filter { it !in msg }
        need(missing.isEmpty(), "빠진 키 $missing")
        val extra = msg.keys.map { it as String }.filter { it !in required && it !in optional }.sorted()
        need(extra.isEmpty(), "모르는 키 $extra")
    }

    private fun seq(msg: Map<*, *>) = need((msg["seq"] as? Long)?.let { it >= 1 } == true, "seq 는 1 이상 정수")

    private fun hex(msg: Map<*, *>) {
        if ("hex" in msg) need((msg["hex"] as? String)?.let(HEX::matches) == true, "hex 는 대문자 16진수, 짝수 길이")
    }
}
