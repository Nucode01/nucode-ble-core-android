package kr.co.nucode.ble.peripheral.contract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 상대 agent 의 메시지 처리(lab/peripheral-role.md §중계 메시지). 시나리오를 읽지 않고, 받은 `central` 단계 하나를 [central] 로 실행해 응답한다.
 * [run] 은 중계가 끊길 때까지 돈다. 요청은 받은 차례대로 하나씩 처리한다(대상이 응답마다 기다린다).
 *
 * @param central 이 폰의 ble-core central. 실패는 [RoleCentralFailure] 로 던진다.
 * @param beforeScenario `prepare` 때 앞 시나리오 정리 뒤에 부른다. 플랫폼 한도(Android 스캔 시작 수)는 여기서 기다린다.
 */
internal class RoleAgent(
    private val link: RelayLink,
    private val central: RoleCentral,
    private val beforeScenario: suspend () -> Unit = {},
) {
    private val reader = RoleReader(emptySet())

    @Volatile
    private var gatt: RoleGatt? = null

    /** 중계가 끊기거나 규칙에 어긋난 줄이 오면 돌아온다. 돌아오기 전에 연결을 끊는다. */
    suspend fun run() {
        central.onNotification = { ref ->
            gatt?.let { g -> runCatching { link.send(mapOf("ev" to "notify", "char" to g.charSymbol(ref))) } }
        }
        try {
            while (true) {
                val line = link.receive() ?: break
                val msg = try {
                    RelayMessage.parse(line)
                } catch (e: Exception) {
                    break
                }
                if (RelayMessage.checkFromTarget(msg) != null) break
                val reply = handle(msg)
                withContext(Dispatchers.IO) { link.send(reply) }
            }
        } finally {
            central.onNotification = null
            runCatching { central.finish() }
            link.close()
        }
    }

    private suspend fun handle(msg: Map<*, *>): Map<String, Any?> {
        val op = msg["op"] as String
        val head = mapOf("re" to op, "seq" to msg["seq"])
        return try {
            when (op) {
                "prepare" -> {
                    gatt = null
                    central.finish()
                    gatt = reader.readGatt(msg["gatt"], (msg["gatt"] as Map<*, *>)["name"] as String)
                    beforeScenario()
                    head + ("ok" to true)
                }
                "finish" -> {
                    central.finish()
                    head + ("ok" to true)
                }
                else -> head + ("ok" to true) + perform(reader.step(msg["step"] as Map<*, *>) as RoleStep.Central)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RoleCentralFailure) {
            if (op == "perform") head + ("ok" to false) + ("code" to e.code) else head + ("ok" to false) + ("error" to "core ${e.code}")
        } catch (e: Exception) {
            head + ("ok" to false) + ("error" to "${e::class.java.simpleName}: ${e.message ?: "-"}")
        }
    }

    /** 단계 하나 → 응답에 더할 값. */
    private suspend fun perform(step: RoleStep.Central): Map<String, Any?> {
        val g = gatt ?: error("prepare 전의 단계")
        fun ref() = g.ref(step.char ?: error("char 가 없다"))
        when (step.name) {
            "scan" -> return mapOf("found" to central.scan(g.services.getValue(step.service!!).uuid, step.timeoutMs))
            "read" -> return mapOf("hex" to central.read(ref()).toHex())
            "connect" -> central.connect()
            "disconnect" -> central.disconnect()
            "write" -> central.write(ref(), step.value ?: error("hex · pattern 이 없다"), step.withResponse)
            "subscribe" -> central.subscribe(ref())
            "unsubscribe" -> central.unsubscribe(ref())
            else -> error("모르는 central 동작 ${step.name}")
        }
        return emptyMap()
    }
}
