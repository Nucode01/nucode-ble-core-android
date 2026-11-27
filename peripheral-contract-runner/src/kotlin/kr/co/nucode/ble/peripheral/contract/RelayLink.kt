package kr.co.nucode.ble.peripheral.contract

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.Writer
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * 중계와의 TCP 연결 하나. 한 줄이 메시지 하나다(UTF-8).
 * 쓰기는 잠금 하나로 줄 단위를 지킨다: 응답과 `ev` 가 서로 다른 스레드에서 나와도 생긴 순서대로 한 줄씩 나간다.
 */
internal class RelayLink(private val socket: Socket) : Closeable {
    private val reader: BufferedReader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
    private val writer: Writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
    private val writeLock = Any()

    /** 줄 하나를 보낸다. 연결이 끊겼으면 [IOException]. */
    fun send(message: Map<String, Any?>) = synchronized(writeLock) {
        writer.write(RelayMessage.encode(message))
        writer.write("\n")
        writer.flush()
    }

    /** 다음 줄. 상대가 닫았으면 null. 읽는 쪽은 하나만 둔다. */
    suspend fun receive(): String? = runInterruptible(Dispatchers.IO) {
        try {
            reader.readLine()
        } catch (_: IOException) {
            null
        }
    }

    override fun close() = socket.close()

    companion object {
        /** `<주소>:<포트>` 로 접속하고 `hello` 를 보낸다. */
        fun open(address: String, role: String, platform: String, timeoutMs: Int = 5_000): RelayLink {
            val host = address.substringBeforeLast(':')
            val port = address.substringAfterLast(':').toInt()
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.tcpNoDelay = true
            return RelayLink(socket).also { it.send(mapOf("hello" to role, "platform" to platform, "format" to RelayMessage.FORMAT)) }
        }
    }
}
