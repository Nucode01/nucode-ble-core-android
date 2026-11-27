package kr.co.nucode.ble.peripheral.contract

import java.io.BufferedReader
import java.io.Writer
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kr.co.nucode.ble.contract.ContractJson
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 원격 central 의 응답 해석: code · error · 늦은 응답 · 알림 순서 · 중계 끊김. 상대 자리는 시험이 줄을 직접 쓴다. */
class RemoteCentralTest {
    private val reader = RoleReader(setOf("GATT_STATUS_FAILED"))
    private val gattDoc = ContractJson.parse(
        """
        {"format": 1, "name": "lab",
         "services": {"lab": {"uuid": "c3a70000-5b1e-4f7a-9c2d-37a1b2c3d400"}},
         "characteristics": {
           "lab.tx": {"service": "lab", "uuid": "c3a70001-5b1e-4f7a-9c2d-37a1b2c3d400", "properties": ["read", "notify"], "value": "00"},
           "lab.rx": {"service": "lab", "uuid": "c3a70002-5b1e-4f7a-9c2d-37a1b2c3d400", "properties": ["read", "write"]}}}
        """,
    ) as Map<*, *>
    private val gatt = reader.readGatt(gattDoc, "lab")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = ServerSocket(0)

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    /** 상대(와 중계) 자리. */
    private inner class Peer(socket: Socket) {
        private val input: BufferedReader = socket.getInputStream().bufferedReader()
        private val output: Writer = socket.getOutputStream().bufferedWriter()
        val socket = socket

        fun next(): Map<*, *> = RelayMessage.parse(input.readLine()).also {
            assertEquals("대상이 보낸 줄이 규칙에 맞아야 한다: $it", null, if ("hello" in it) RelayMessage.checkHello(it) else RelayMessage.checkFromTarget(it))
        }

        fun send(msg: Map<String, Any?>) {
            val line = RelayMessage.encode(msg)
            assertEquals("시험이 쓴 줄이 규칙에 맞아야 한다: $line", null, RelayMessage.checkFromCounterpart(RelayMessage.parse(line)))
            output.write(line + "\n")
            output.flush()
        }

        /** 다음 요청을 받아 같은 re · seq 로 응답한다. */
        fun answer(vararg extra: Pair<String, Any?>): Map<*, *> = next().also { req -> send(mapOf("re" to req["op"], "seq" to req["seq"]) + extra) }
    }

    /** 원격 central 을 만들고 prepare 까지 마친다. */
    private suspend fun connected(): Pair<RemoteCentral, Peer> {
        val accept = scope.async { Peer(server.accept()) }
        val remote = RemoteCentral(RelayLink.open("127.0.0.1:${server.localPort}", "target", "android"), scope)
        val peer = accept.await()
        assertEquals("target", peer.next()["hello"])
        val prepared = scope.async { remote.prepare("x", gatt, gattDoc) }
        val req = peer.answer("ok" to true)
        assertEquals(gattDoc, req["gatt"])
        prepared.await()
        return remote to peer
    }

    @Test
    fun `a core failure code becomes RoleCentralFailure and an error becomes a runner failure`() = runBlocking {
        val (remote, peer) = connected()
        val read = scope.async { runCatching { remote.read(gatt.ref("lab.rx")) } }
        assertEquals(mapOf("central" to "read", "char" to "lab.rx"), peer.answer("ok" to false, "code" to "GATT_STATUS_FAILED")["step"])
        assertEquals("GATT_STATUS_FAILED", (read.await().exceptionOrNull() as RoleCentralFailure).code)

        val connect = scope.async { runCatching { remote.connect() } }
        peer.answer("ok" to false, "error" to "no device from scan")
        val e = connect.await().exceptionOrNull()
        assertTrue("$e", e is RelayFailure && "no device from scan" in e.message!!)
    }

    @Test
    fun `steps carry the scenario symbols and an empty read is an empty value`() = runBlocking {
        val (remote, peer) = connected()
        val scan = scope.async { remote.scan(gatt.services.getValue("lab").uuid, 3_000) }
        assertEquals(mapOf("central" to "scan", "service" to "lab", "timeoutMs" to 3_000L), peer.answer("ok" to true, "found" to false)["step"])
        assertEquals(false, scan.await())

        val write = scope.async { remote.write(gatt.ref("lab.rx"), byteArrayOf(1, 0x0A), withResponse = false) }
        assertEquals(mapOf("central" to "write", "char" to "lab.rx", "hex" to "010A", "mode" to "withoutResponse"), peer.answer("ok" to true)["step"])
        write.await()

        val read = scope.async { remote.read(gatt.ref("lab.tx")) }
        peer.answer("ok" to true, "hex" to "")
        assertEquals(0, read.await().size)
    }

    @Test
    fun `a notification sent before the reply is seen before the step returns`() = runBlocking {
        val (remote, peer) = connected()
        val seen = mutableListOf<String>()
        remote.onNotification = { ref -> synchronized(seen) { seen += "notify ${gatt.charSymbol(ref)}" } }
        val subscribe = scope.async { remote.subscribe(gatt.ref("lab.tx")).also { synchronized(seen) { seen += "subscribe returned" } } }
        val req = peer.next()
        peer.send(mapOf("ev" to "notify", "char" to "lab.tx", "hex" to "01"))
        peer.send(mapOf("re" to "perform", "seq" to req["seq"], "ok" to true))
        subscribe.await()
        assertEquals(listOf("notify lab.tx", "subscribe returned"), seen)
    }

    @Test(timeout = 30_000)
    fun `a reply after the limit fails the step and is not taken by the next request`() = runBlocking {
        val (remote, peer) = connected()
        val scan = scope.async { runCatching { remote.scan(gatt.services.getValue("lab").uuid, 100) } }
        val late = peer.next()
        val e = scan.await().exceptionOrNull()
        assertTrue("$e", e is RelayFailure && "시간 초과" in e.message!!)

        val disconnect = scope.async { runCatching { remote.disconnect() } }
        val next = peer.next()
        peer.send(mapOf("re" to "perform", "seq" to late["seq"], "ok" to true, "found" to true))
        peer.send(mapOf("re" to "perform", "seq" to next["seq"], "ok" to true))
        assertTrue(disconnect.await().isSuccess)
        assertEquals((late["seq"] as Long) + 1, next["seq"])
    }

    @Test
    fun `a closed relay fails the waiting step, stays closed and fails the scenario`() = runBlocking {
        val (remote, peer) = connected()
        val connect = scope.async { runCatching { remote.connect() } }
        peer.next()
        withContext(Dispatchers.IO) { peer.socket.close() }
        val e = connect.await().exceptionOrNull()
        assertTrue("$e", e is RelayFailure && e.message == RemoteCentral.RELAY_CLOSED)
        assertTrue(remote.closed)
        try {
            remote.read(gatt.ref("lab.rx"))
            fail("닫힌 뒤에는 보내지 않는다")
        } catch (e: RelayFailure) {
            assertEquals(RemoteCentral.RELAY_CLOSED, e.message)
        }
    }

    @Test
    fun `the engine reports relay closed and cleanup does not throw`() = runBlocking {
        val (remote, peer) = connected()
        val scenario = reader.readScenario(
            ContractJson.parse(
                """{"format": 1, "id": "x", "summary": "s", "status": "draft", "runsOn": ["sim"], "gatt": "lab",
                    "steps": [{"central": "scan", "service": "lab"}, {"central": "connect"}], "expect": {}}""",
            ),
            "x",
            mapOf("lab" to gatt),
        )
        val parts = SimParts(null)
        val report = scope.async { RoleEngine(parts.target(remote)).run(scenario) }
        peer.answer("ok" to true, "found" to true)
        peer.next()
        withContext(Dispatchers.IO) { peer.socket.close() }
        val last = report.await().lines().last()
        assertTrue(last, last.startsWith("CONTRACT|android|x|verdict|FAIL|steps[1]") && RemoteCentral.RELAY_CLOSED in last)
    }
}
