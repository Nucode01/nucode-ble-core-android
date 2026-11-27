package kr.co.nucode.ble.sample

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleClient
import kr.co.nucode.ble.BleDisconnectReason
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleScanFilter
import kr.co.nucode.ble.BleScanMode
import kr.co.nucode.ble.BleScanOptions
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.BleWriteMode
import kr.co.nucode.ble.BleWriteOptions
import kr.co.nucode.ble.CharacteristicRef
import kr.co.nucode.ble.ConnectionState
import kr.co.nucode.ble.PeripheralId
import kr.co.nucode.ble.ScanRequest
import kr.co.nucode.ble.ServiceRef
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.contract.RoleCentral
import kr.co.nucode.ble.peripheral.contract.RoleCentralFailure

/**
 * 상대 agent 가 쓰는 ble-core central(contract/peripheral-role/README.md §상대 central 동작). 설정은 기본값이다.
 * core 실패는 [RoleCentralFailure] 로 바꾼다. 알림 수집은 subscribe 전에 시작하고 unsubscribe · finish 때 멈춘다.
 */
internal class BleCoreRoleCentral(private val client: BleClient, private val scope: CoroutineScope) : RoleCentral {
    override var onNotification: ((LocalCharacteristicRef) -> Unit)? = null

    private var found: PeripheralId? = null

    /** 가장 최근 scan 으로 찾은 기기. 없으면 null. */
    val foundId: PeripheralId? get() = found
    private val collectors = HashMap<LocalCharacteristicRef, Job>()
    private val scanStarts = ArrayDeque<Long>()

    override suspend fun scan(service: BleUuid, timeoutMs: Long): Boolean = core {
        scanStarts += SystemClock.elapsedRealtime()
        client.startScan(ScanRequest(filter = BleScanFilter(serviceUuids = listOf(service)), options = BleScanOptions(BleScanMode.LowLatency)))
        try {
            val hit = withTimeoutOrNull(timeoutMs) { client.scanResults.first() }
            if (hit != null) found = hit.peripheralId
            hit != null
        } finally {
            client.stopScan()
        }
    }

    /**
     * core 의 connect 는 연결 시도가 시작되면 돌아온다(contract/states.md §4). 계약의 connect 는 Ready 까지이므로
     * 상태가 Ready 가 되거나 연결 실패(Disconnected(Failed))로 끝날 때까지 기다린다.
     */
    override suspend fun connect() {
        val session = session()
        val before = session.connectionState.value
        core { session.connect() }
        if (before == ConnectionState.Ready) return
        val settled = withTimeoutOrNull(CONNECT_SETTLE_MS) {
            session.connectionState.first { it != before && (it == ConnectionState.Ready || it is ConnectionState.Disconnected) }
        } ?: error("connect 뒤 ${CONNECT_SETTLE_MS}ms 안에 Ready 도 실패도 아니다(${session.connectionState.value})")
        if (settled is ConnectionState.Disconnected) {
            val reason = settled.reason
            if (reason is BleDisconnectReason.Failed) throw RoleCentralFailure(reason.failure.code.value)
            error("connect 중 연결이 끝났다: $reason")
        }
    }

    /** 다음 시나리오가 앞 링크 위에서 시작하지 않게, Disconnected 가 될 때까지 기다린다. */
    override suspend fun disconnect() {
        stopCollectors()
        val id = found ?: return
        val session = client.session(id)
        core { session.disconnect() }
        withTimeoutOrNull(DISCONNECT_SETTLE_MS) { session.connectionState.first { it is ConnectionState.Disconnected } }
            ?: error("disconnect 뒤 ${DISCONNECT_SETTLE_MS}ms 안에 Disconnected 가 아니다(${session.connectionState.value})")
    }

    /** 앞 시나리오의 연결 · 구독을 정리하고, 찾은 기기도 잊는다. */
    override suspend fun finish() {
        try {
            disconnect()
        } finally {
            found = null
        }
    }

    override suspend fun read(ref: LocalCharacteristicRef): ByteArray = core { session().read(ref.core()) }

    override suspend fun write(ref: LocalCharacteristicRef, value: ByteArray, withResponse: Boolean) {
        val mode = if (withResponse) BleWriteMode.WithResponse else BleWriteMode.WithoutResponse
        core { session().write(ref.core(), value, BleWriteOptions(mode = mode)) }
    }

    override suspend fun subscribe(ref: LocalCharacteristicRef) {
        val session = session()
        collectors.remove(ref)?.cancel()
        collectors[ref] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.notifications(ref.core()).collect { onNotification?.invoke(ref) }
        }
        try {
            core { session.subscribe(ref.core()) }
        } catch (e: Exception) {
            collectors.remove(ref)?.cancel()
            throw e
        }
    }

    override suspend fun unsubscribe(ref: LocalCharacteristicRef) {
        core { session().unsubscribe(ref.core()) }
        collectors.remove(ref)?.cancel()
    }

    /**
     * Android 스캔 시작 한도(30초에 5회)에 걸리지 않게 `prepare` 에서 기다린다(lab/peripheral-role.md §중계 메시지).
     * 한 시나리오의 scan 은 2회 이하라, 직전 30초 시작이 3회 이상이면 가장 오래된 것이 창을 벗어날 때까지 기다린다.
     */
    suspend fun awaitScanWindow() {
        while (true) {
            val now = SystemClock.elapsedRealtime()
            while (scanStarts.isNotEmpty() && now - scanStarts.first() >= SCAN_WINDOW_MS) scanStarts.removeFirst()
            if (scanStarts.size < SCAN_STARTS_BEFORE_WAIT) return
            delay(scanStarts.first() + SCAN_WINDOW_MS - now + SCAN_WINDOW_MARGIN_MS)
        }
    }

    private fun session() = client.session(found ?: error("scan ok 로 찾은 기기가 없다"))

    private fun stopCollectors() {
        collectors.values.forEach { it.cancel() }
        collectors.clear()
    }

    private fun LocalCharacteristicRef.core() = CharacteristicRef(ServiceRef(serviceUuid), characteristicUuid)

    private inline fun <T> core(block: () -> T): T = try {
        block()
    } catch (e: BleException) {
        throw RoleCentralFailure(e.failure.code.value, e.message)
    }

    private companion object {
        /** 중계 connect 응답 상한(45초)보다 짧고 core 의 단계 상한 합(최악 38초)보다 길게. core 실패 코드가 늘 그대로 간다. */
        const val CONNECT_SETTLE_MS = 40_000L

        /** core 의 끊김 정리 상한(5초) + 여유. */
        const val DISCONNECT_SETTLE_MS = 8_000L
        const val SCAN_WINDOW_MS = 30_000L
        const val SCAN_WINDOW_MARGIN_MS = 1_000L
        const val SCAN_STARTS_BEFORE_WAIT = 3
    }
}
