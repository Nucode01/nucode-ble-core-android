package kr.co.nucode.ble.peripheral.internal.gatt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.internal.PeripheralFailures
import kr.co.nucode.ble.peripheral.internal.port.GattServerPort
import kr.co.nucode.ble.peripheral.internal.port.OpenResult
import kr.co.nucode.ble.peripheral.internal.port.ServerCallbacks

/**
 * 플랫폼 GATT 서버의 열림과 서비스 등록 순서의 소유자. 모듈 스레드에서만 불린다.
 * 서버는 첫 등록 때 열고 [removeAll] 뒤에도 열어 둔다. 블루투스가 꺼지면 옛 서버는 켜진 뒤에도 쓸 수 없어(기기 확인 4)
 * 닫고, 켜지면 새로 열어 [table] 의 서비스를 다시 올린다(A1).
 * 등록은 [registerLock] 으로 하나씩 한다. 앞 등록의 완료 전에 다음을 넣으면 Android 가 앞의 것을 덮는다.
 */
internal class GattServerHost(
    private val port: GattServerPort,
    private val table: ServiceTable,
    private val registry: CentralRegistry,
    private val callbacks: ServerCallbacks,
    private val timeoutMillis: Long,
    private val ensureReady: () -> Unit,
    private val emit: (PeripheralEvent) -> Unit,
) {
    private var open = false
    private var closed = false

    /** 블루투스가 꺼진 뒤 아직 다시 올리지 않은 서비스가 있다. 다시 올리기는 등록 순서([registerLock]) 안에서만 한다. */
    private var needsRestore = false

    /** 블루투스 꺼짐마다 는다. 다시 올리는 도중에 또 꺼졌는지 가린다. */
    private var adapterEpoch = 0
    private val registerLock = Mutex()
    private var pending: Pair<BleUuid, CompletableDeferred<Outcome>>? = null

    private sealed interface Outcome {
        data class Added(val status: Int) : Outcome
        data class Aborted(val failure: BleFailure) : Outcome
    }

    suspend fun add(service: LocalService) = registerLock.withLock {
        ensureNotClosed()
        table.validate(service)?.let { throw BleException(it) }
        ensureReady()
        openIfNeeded()?.let { throw BleException(it) }
        // 앱이 모듈보다 먼저 블루투스 켜짐을 보고 등록해도, 목록에 남은 서비스를 먼저 다시 올린다.
        if (needsRestore && !restoreLocked()) throw PeripheralFailures.exception(FailureCode.ADAPTER_UNAVAILABLE)
        register(service)?.let { throw BleException(it) }
        table.define(service, registry.ids)
    }

    /** 멱등. 다시 올리기와 섞이지 않게 등록 순서 안에서 지운다. 서버가 닫혀 있으면(블루투스 꺼짐) 목록에서만 지운다. */
    suspend fun remove(uuid: BleUuid) = registerLock.withLock {
        ensureNotClosed()
        if (table.services.value.none { it.uuid == uuid }) return@withLock
        val refs = table.remove(uuid)
        if (open) port.removeService(uuid)
        registry.forget(refs)
    }

    suspend fun removeAll() = registerLock.withLock {
        ensureNotClosed()
        if (open) port.clearServices()
        table.clear()
        registry.forgetAll()
        needsRestore = false
    }

    fun onServiceAdded(status: Int, uuid: BleUuid) {
        val (expected, done) = pending ?: return
        if (expected == uuid) done.complete(Outcome.Added(status))
    }

    /** 블루투스 꺼짐. 서버를 닫고 기다리던 등록을 끝낸다. 서비스 목록(등록 의도)은 남긴다. */
    fun onAdapterLost() {
        adapterEpoch++
        pending?.second?.complete(Outcome.Aborted(PeripheralFailures.of(FailureCode.ADAPTER_UNAVAILABLE)))
        needsRestore = table.services.value.isNotEmpty()
        closeServer()
    }

    /** 블루투스가 다시 켜졌다. 서비스를 다시 올린다. 광고는 다시 시작하지 않는다. */
    suspend fun restore() = registerLock.withLock {
        if (closed || !needsRestore) return@withLock
        if (openIfNeeded() != null) return@withLock
        restoreLocked()
    }

    /**
     * 목록의 서비스를 다시 올린다. OS 가 거절한 것만 목록에서 빼고 [PeripheralEvent.ServiceRestoreFailed] 로 알린다.
     * 도중에 블루투스가 다시 꺼지면 멈추고 목록을 그대로 둔 채 false 를 돌려준다. 다음 켜짐에서 처음부터 다시 올린다.
     */
    private suspend fun restoreLocked(): Boolean {
        val epoch = adapterEpoch
        needsRestore = false
        for (service in table.services.value) {
            val failure = register(service)
            if (epoch != adapterEpoch || closed) return false
            if (failure == null) continue
            registry.forget(table.remove(service.uuid))
            emit(PeripheralEvent.ServiceRestoreFailed(service.uuid, failure))
        }
        return true
    }

    fun close(failure: BleFailure) {
        closed = true
        needsRestore = false
        pending?.second?.complete(Outcome.Aborted(failure))
        if (open) port.clearServices()
        closeServer()
    }

    private fun ensureNotClosed() {
        if (closed) throw PeripheralFailures.exception(PeripheralFailureCodes.PERIPHERAL_CLOSED)
    }

    private fun closeServer() {
        if (!open) return
        open = false
        port.close()
    }

    private fun openIfNeeded(): BleFailure? {
        if (open) return null
        return when (port.open(callbacks)) {
            OpenResult.Opened -> {
                open = true
                null
            }
            OpenResult.AdapterUnavailable -> PeripheralFailures.of(FailureCode.ADAPTER_UNAVAILABLE)
            OpenResult.PermissionDenied -> PeripheralFailures.of(
                FailureCode.PERMISSION_DENIED,
                platformDetail = PeripheralFailures.android("android.security", apiOperation = API_OPEN),
            )
        }
    }

    private suspend fun register(service: LocalService): BleFailure? {
        val done = CompletableDeferred<Outcome>()
        pending = service.uuid to done
        try {
            if (!port.addService(service)) return addFailed(null, API_ADD)
            val outcome = try {
                withTimeoutOrNull(timeoutMillis) { done.await() }
            } catch (e: CancellationException) {
                // 호출자가 떠나도 OS 는 등록을 마칠 수 있다. 목록과 어긋나지 않게 지운다.
                port.removeService(service.uuid)
                throw e
            }
            return when (outcome) {
                is Outcome.Added -> if (outcome.status == 0) null else addFailed(outcome.status, "onServiceAdded")
                is Outcome.Aborted -> outcome.failure
                null -> {
                    port.removeService(service.uuid)
                    PeripheralFailures.of(FailureCode.OPERATION_TIMEOUT, message = "onServiceAdded timed out")
                }
            }
        } finally {
            if (pending?.second === done) pending = null
        }
    }

    private fun addFailed(status: Int?, operation: String): BleFailure = PeripheralFailures.of(
        PeripheralFailureCodes.SERVICE_ADD_FAILED,
        platformDetail = PeripheralFailures.android("android.bluetooth.gatt.server", statusCode = status, apiOperation = operation),
    )

    companion object {
        const val API_OPEN = "openGattServer"
        const val API_ADD = "addService"
    }
}
