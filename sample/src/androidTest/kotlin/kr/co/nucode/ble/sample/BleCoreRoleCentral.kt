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
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleScanFilter
import kr.co.nucode.ble.BleScanMode
import kr.co.nucode.ble.BleScanOptions
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.BleWriteMode
import kr.co.nucode.ble.BleWriteOptions
import kr.co.nucode.ble.CharacteristicRef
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

    override suspend fun connect() {
        val id = found ?: error("scan ok 로 찾은 기기가 없다")
        core { client.connect(id) }
    }

    override suspend fun disconnect() {
        stopCollectors()
        val id = found ?: return
        core { client.session(id).disconnect() }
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
        const val SCAN_WINDOW_MS = 30_000L
        const val SCAN_WINDOW_MARGIN_MS = 1_000L
        const val SCAN_STARTS_BEFORE_WAIT = 3
    }
}
