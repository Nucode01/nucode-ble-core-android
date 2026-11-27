package kr.co.nucode.ble.peripheral.contract

import java.io.BufferedReader
import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * 시험용 중계. lab/peripheral_relay.py 처럼 두 연결의 `hello` 를 받고, 나머지 줄을 규칙으로 읽은 뒤 반대편에 그대로 넘긴다.
 * 어긋난 줄은 [violations] 에 남기고 두 연결을 닫는다.
 */
internal class TestRelay : Closeable {
    private val server = ServerSocket(0)
    val address = "127.0.0.1:${server.localPort}"
    val violations: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** 넘긴 줄(보낸 쪽 역할, 줄). */
    val lines: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())

    init {
        thread(isDaemon = true, name = "test-relay") {
            val byRole = HashMap<String, Pair<Socket, BufferedReader>>()
            runCatching {
                while (byRole.size < 2) {
                    val s = server.accept().also { sockets += it }
                    val reader = s.getInputStream().bufferedReader()
                    val hello = RelayMessage.parse(reader.readLine())
                    RelayMessage.checkHello(hello)?.let { violations += "hello: $it"; close(); return@thread }
                    byRole[hello["hello"] as String] = s to reader
                }
            }.onFailure { return@thread }
            val target = byRole.getValue("target")
            val counterpart = byRole.getValue("counterpart")
            pipe("target", target, counterpart) { RelayMessage.checkFromTarget(it) }
            pipe("counterpart", counterpart, target) { RelayMessage.checkFromCounterpart(it) }
        }
    }

    /** hello 를 읽은 [src] reader 를 그대로 쓴다. 새 reader 를 만들면 hello 뒤에 이미 읽어 둔 줄을 잃는다. */
    private fun pipe(from: String, src: Pair<Socket, BufferedReader>, dst: Pair<Socket, BufferedReader>, check: (Map<*, *>) -> String?) =
        thread(isDaemon = true, name = "test-relay-$from") {
        val reader = src.second
        val writer = dst.first.getOutputStream().bufferedWriter()
        runCatching {
            while (true) {
                val line = reader.readLine() ?: break
                val why = runCatching { check(RelayMessage.parse(line)) }.getOrElse { it.message }
                if (why != null) {
                    violations += "$from: $why: $line"
                    break
                }
                lines += from to line
                writer.write(line + "\n")
                writer.flush()
            }
        }
        close()
    }

    override fun close() {
        runCatching { server.close() }
        sockets.toList().forEach { runCatching { it.close() } }
    }
}
