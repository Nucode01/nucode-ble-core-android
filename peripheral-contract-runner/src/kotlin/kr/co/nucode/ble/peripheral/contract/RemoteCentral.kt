package kr.co.nucode.ble.peripheral.contract

import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef

/**
 * 시험 대상 쪽의 상대 central(lab/peripheral-role.md §중계 메시지). 단계를 `perform` 으로 보내고 응답을 기다린다.
 * 한 실행(여러 시나리오) 동안 연결 하나와 `seq` 하나를 쓴다. 중계가 끊기면 [closed] 가 되고 다시 접속하지 않는다.
 *
 * 실패 종류: 응답의 `code` 는 [RoleCentralFailure](결과 줄). `error` · 기다림 시간 초과 · 중계 끊김은 [RelayFailure](러너 오류, 단계 실패).
 */
internal class RemoteCentral(private val link: RelayLink, scope: CoroutineScope) : RoleCentral, Closeable {
    override var onNotification: ((LocalCharacteristicRef) -> Unit)? = null

    @Volatile
    var closed: Boolean = false
        private set

    private val lock = Any()
    private var nextSeq = 1L
    private val pending = HashMap<Long, Pair<String, CompletableDeferred<Map<*, *>>>>()

    @Volatile
    private var gatt: RoleGatt? = null

    private val readerJob: Job = scope.launch(Dispatchers.IO) { readLoop() }

    /** 시나리오 시작. 상대는 앞 시나리오의 연결 · 구독을 정리하고 [gattDoc] 으로 기호를 UUID 로 바꾼다. */
    suspend fun prepare(scenarioId: String, gatt: RoleGatt, gattDoc: Map<*, *>) {
        this.gatt = gatt
        request("prepare", mapOf("scenario" to scenarioId, "gatt" to gattDoc), PREPARE_REPLY_MS)
    }

    override suspend fun scan(service: BleUuid, timeoutMs: Long): Boolean {
        val step = mapOf("central" to "scan", "service" to gatt().serviceSymbol(service), "timeoutMs" to timeoutMs)
        return perform(step, timeoutMs + SCAN_EXTRA_MS)["found"] == true
    }

    override suspend fun connect() {
        perform(mapOf("central" to "connect"), CONNECT_REPLY_MS)
    }

    override suspend fun disconnect() {
        perform(mapOf("central" to "disconnect"), RELAY_REPLY_MS)
    }

    /** 엔진 정리 단계. 연결을 끊고 구독을 비운다. 연결이 없으면 상대는 아무 일 없이 성공한다. */
    override suspend fun finish() {
        if (closed) return
        request("finish", emptyMap(), RELAY_REPLY_MS)
    }

    override suspend fun read(ref: LocalCharacteristicRef): ByteArray =
        hexBytes(perform(charStep("read", ref), RELAY_REPLY_MS)["hex"] as? String ?: "")

    override suspend fun write(ref: LocalCharacteristicRef, value: ByteArray, withResponse: Boolean) {
        val step = charStep("write", ref) + ("hex" to value.toHex()) + (if (withResponse) emptyMap() else mapOf("mode" to "withoutResponse"))
        perform(step, RELAY_REPLY_MS)
    }

    override suspend fun subscribe(ref: LocalCharacteristicRef) {
        perform(charStep("subscribe", ref), RELAY_REPLY_MS)
    }

    override suspend fun unsubscribe(ref: LocalCharacteristicRef) {
        perform(charStep("unsubscribe", ref), RELAY_REPLY_MS)
    }

    override fun close() {
        closed = true
        readerJob.cancel()
        link.close()
        failPending()
    }

    private fun gatt(): RoleGatt = gatt ?: throw RelayFailure("prepare 전의 단계")

    private fun charStep(name: String, ref: LocalCharacteristicRef) = mapOf("central" to name, "char" to gatt().charSymbol(ref))

    private suspend fun perform(step: Map<String, Any?>, limitMs: Long): Map<*, *> {
        val reply = request("perform", mapOf("step" to step), limitMs)
        reply["code"]?.let { throw RoleCentralFailure(it as String) }
        return reply
    }

    /** 요청 하나를 보내고 같은 `re` · `seq` 의 응답을 [limitMs] 까지 기다린다. `ok false` 의 `error` 는 [RelayFailure]. */
    private suspend fun request(op: String, body: Map<String, Any?>, limitMs: Long): Map<*, *> {
        if (closed) throw RelayFailure(RELAY_CLOSED)
        val answer = CompletableDeferred<Map<*, *>>()
        val seq = synchronized(lock) { nextSeq++.also { pending[it] = op to answer } }
        try {
            withContext(Dispatchers.IO) { link.send(mapOf("op" to op, "seq" to seq) + body) }
        } catch (e: IOException) {
            close()
            throw RelayFailure(RELAY_CLOSED)
        }
        // 응답은 실제 시간으로 기다린다. 시험의 가상 시간이 소켓 응답을 앞질러 시간 초과를 내지 않게 한다.
        val reply = withContext(Dispatchers.IO) { withTimeoutOrNull(limitMs) { answer.await() } }
        synchronized(lock) { pending.remove(seq) }
        reply ?: throw RelayFailure(if (closed) RELAY_CLOSED else "$op seq $seq 응답 시간 초과(${limitMs}ms)")
        if (reply["ok"] == false && "error" in reply) throw RelayFailure("상대 오류: ${reply["error"]}")
        return reply
    }

    private suspend fun readLoop() {
        while (true) {
            val line = link.receive() ?: break
            val msg = try {
                RelayMessage.parse(line).also { msg -> RelayMessage.checkFromCounterpart(msg)?.let { throw RelayFailure(it) } }
            } catch (e: Exception) {
                // 중계도 같은 규칙으로 읽고 어긋나면 닫는다. 대상도 더 믿지 않고 끊는다.
                break
            }
            if (msg["ev"] == "notify") {
                val g = gatt ?: continue
                val char = msg["char"] as String
                if (char in g.characteristics) onNotification?.invoke(g.ref(char))
                continue
            }
            val seq = msg["seq"] as Long
            val waiting = synchronized(lock) { pending[seq] }
            // 늦게 온 응답(이미 시간 초과로 버린 seq)과 다른 요청의 응답은 버린다.
            if (waiting != null && waiting.first == msg["re"]) waiting.second.complete(msg)
        }
        closed = true
        link.close()
        failPending()
    }

    private fun failPending() {
        val all = synchronized(lock) { pending.values.toList() }
        all.forEach { it.second.completeExceptionally(RelayFailure(RELAY_CLOSED)) }
    }

    companion object {
        /** lab/peripheral-role.md §중계 메시지 기다림 상한. */
        const val RELAY_REPLY_MS = 10_000L
        const val PREPARE_REPLY_MS = 40_000L
        const val CONNECT_REPLY_MS = 45_000L
        const val SCAN_EXTRA_MS = 5_000L
        const val RELAY_CLOSED = "relay closed"
    }
}

/** 중계 쪽 실패(상대의 `error`, 응답 시간 초과, 중계 끊김). 엔진은 러너 오류(단계 실패)로 남긴다. */
internal class RelayFailure(message: String) : Exception(message)
