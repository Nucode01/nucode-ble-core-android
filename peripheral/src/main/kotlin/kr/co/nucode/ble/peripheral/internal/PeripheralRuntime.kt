package kr.co.nucode.ble.peripheral.internal

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.KnownCentral
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.NotifyResult
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.internal.gatt.CentralRegistry
import kr.co.nucode.ble.peripheral.internal.gatt.GattServerHost
import kr.co.nucode.ble.peripheral.internal.gatt.NotifySender
import kr.co.nucode.ble.peripheral.internal.gatt.RequestResponder
import kr.co.nucode.ble.peripheral.internal.gatt.ServiceTable
import kr.co.nucode.ble.peripheral.internal.gatt.ValueCommands
import kr.co.nucode.ble.peripheral.internal.port.GattServerPort
import kr.co.nucode.ble.peripheral.internal.port.ServerCallbacks
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.BlePeripheralConfig
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.internal.adapter.AdapterWatcher
import kr.co.nucode.ble.peripheral.internal.advertising.AdvertisingController
import kr.co.nucode.ble.peripheral.internal.port.AdapterPort
import kr.co.nucode.ble.peripheral.internal.port.AdvertiserPort
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole

/**
 * [BlePeripheral] 구현. 단일 스레드 [dispatcher] 와 닫힘 상태의 소유자다.
 * 모든 명령과 플랫폼 콜백은 [dispatcher] 위에서 돈다. 콜백은 [post] 로 옮겨 온다.
 * 어댑터 전이 · close · 연결 사건이 여러 소유자에 걸치는 순서는 여기 한 곳에 적는다.
 *
 * @param dispatcher 시험이 가상 시간 디스패처를 넣는다. null 이면 전용 스레드를 만들고 close 때 닫는다.
 */
internal class PeripheralRuntime(
    config: BlePeripheralConfig,
    private val adapterPort: AdapterPort,
    advertiserPort: AdvertiserPort,
    serverPort: GattServerPort,
    dispatcher: CoroutineDispatcher? = null,
) : BlePeripheral {
    private val ownedExecutor: ExecutorCoroutineDispatcher? = if (dispatcher == null) {
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "ble-peripheral").apply { isDaemon = true } }
            .asCoroutineDispatcher()
    } else {
        null
    }
    private val context: CoroutineContext = dispatcher ?: ownedExecutor!!
    private val scope = CoroutineScope(SupervisorJob() + context)
    private val closed = AtomicBoolean(false)

    /** 들어와서 아직 끝나지 않은 명령 수. 전용 스레드는 이 수가 0 이 된 뒤에 닫는다. */
    private val activeCommands = AtomicInteger(0)

    private val adapter: AdapterWatcher = AdapterWatcher(
        port = adapterPort,
        onLost = { role, _ -> onAdapterLost(role) },
        onReturned = { role -> onAdapterReturned(role) },
    )

    private val advertising = AdvertisingController(
        port = advertiserPort,
        timeoutMillis = config.operationTimeoutMillis,
        post = ::post,
        ensureReady = { adapter.ensureReady(PeripheralRole.Advertise, AdvertisingController.API_START) },
    )

    private val _events = MutableSharedFlow<PeripheralEvent>(extraBufferCapacity = config.eventBufferCapacity)
    private val table = ServiceTable()
    private val registry = CentralRegistry()
    private val responder = RequestResponder(serverPort, table, registry, ::emit)
    private val sender = NotifySender(serverPort, config.operationTimeoutMillis)
    private val values = ValueCommands(table, registry, sender)
    private val server = GattServerHost(
        port = serverPort,
        table = table,
        registry = registry,
        callbacks = ServerCallbackRouter(),
        timeoutMillis = config.operationTimeoutMillis,
        ensureReady = { adapter.ensureReady(PeripheralRole.Server, GattServerHost.API_OPEN) },
        emit = ::emit,
    )

    override val adapterState: StateFlow<AdapterState> = adapter.state
    override val advertisingState: StateFlow<AdvertisingState> = advertising.state
    override val services: StateFlow<List<LocalService>> = table.services
    override val centrals: StateFlow<List<KnownCentral>> = registry.centrals
    override val events: Flow<PeripheralEvent> = _events.asSharedFlow()

    init {
        adapterPort.startListening { post { adapter.refresh() } }
    }

    override suspend fun startAdvertising(request: AdvertiseRequest) = command { advertising.start(request) }

    override suspend fun stopAdvertising() = cleanupCommand { advertising.stop() }

    override suspend fun addService(service: LocalService) = command { server.add(service) }

    override suspend fun removeService(uuid: BleUuid) = cleanupCommand { server.remove(uuid) }

    override suspend fun removeAllServices() = cleanupCommand { server.removeAll() }

    override suspend fun setValue(characteristic: LocalCharacteristicRef, value: ByteArray, central: CentralId?) =
        command { values.setValue(characteristic, value, central) }

    override suspend fun notify(characteristic: LocalCharacteristicRef, value: ByteArray, central: CentralId?): NotifyResult =
        command { values.notify(characteristic, value, central) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.launch {
            adapterPort.stopListening()
            val failure = PeripheralFailures.of(PeripheralFailureCodes.PERIPHERAL_CLOSED)
            advertising.close(failure)
            sender.abort(failure)
            server.close(failure)
            registry.clear()
            table.clear()
            // 잠금을 기다리던 명령이 PERIPHERAL_CLOSED 로 끝날 때까지 스레드를 닫지 않는다. 닫힌 실행기는 재개를 거절한다.
            var polls = CLOSE_DRAIN_MILLIS / DRAIN_POLL_MILLIS
            while (activeCommands.get() > 0 && polls-- > 0) delay(DRAIN_POLL_MILLIS)
            ownedExecutor?.close()
        }
    }

    /**
     * 블루투스 꺼짐 · 권한 상실. 광고는 실패 상태로 끝내고, 서버는 닫고 central 목록을 비운다.
     * 서비스 목록은 남긴다(다시 켜지면 [onAdapterReturned] 가 다시 올린다).
     */
    private fun onAdapterLost(role: PeripheralRole) {
        when (role) {
            PeripheralRole.Advertise -> advertising.onAdapterLost()
            PeripheralRole.Server -> {
                sender.abort(PeripheralFailures.of(FailureCode.ADAPTER_UNAVAILABLE))
                server.onAdapterLost()
                registry.clear().forEach { central ->
                    table.leave(central)
                    emit(PeripheralEvent.Disconnected(central))
                }
            }
        }
    }

    private fun onAdapterReturned(role: PeripheralRole) {
        if (role == PeripheralRole.Server) scope.launch { server.restore() }
    }

    private fun emit(event: PeripheralEvent) {
        _events.tryEmit(event)
    }

    /** 플랫폼 서버 콜백을 모듈 스레드로 옮겨 소유자에게 넘긴다. 연결 사건은 목록 · 사본 · 대기 알림을 함께 정리한다. */
    private inner class ServerCallbackRouter : ServerCallbacks {
        override fun onConnectionStateChange(central: CentralId, connected: Boolean) = post {
            if (connected) {
                if (registry.join(central)) {
                    table.join(central)
                    emit(PeripheralEvent.Connected(central))
                }
            } else if (registry.leave(central)) {
                table.leave(central)
                sender.onCentralLeft(central)
                emit(PeripheralEvent.Disconnected(central))
            }
        }

        override fun onServiceAdded(status: Int, serviceUuid: BleUuid) = post { server.onServiceAdded(status, serviceUuid) }

        override fun onCharacteristicReadRequest(central: CentralId, requestId: Int, offset: Int, characteristic: LocalCharacteristicRef) =
            post { responder.onRead(central, requestId, offset, characteristic) }

        override fun onCharacteristicWriteRequest(
            central: CentralId,
            requestId: Int,
            characteristic: LocalCharacteristicRef,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) = post { responder.onWrite(central, requestId, characteristic, preparedWrite, responseNeeded, offset, value) }

        override fun onDescriptorReadRequest(
            central: CentralId,
            requestId: Int,
            offset: Int,
            characteristic: LocalCharacteristicRef,
            descriptor: BleUuid,
        ) = post { responder.onDescriptorRead(central, requestId, offset, characteristic, descriptor) }

        override fun onDescriptorWriteRequest(
            central: CentralId,
            requestId: Int,
            characteristic: LocalCharacteristicRef,
            descriptor: BleUuid,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) = post { responder.onDescriptorWrite(central, requestId, characteristic, descriptor, preparedWrite, responseNeeded, offset, value) }

        override fun onExecuteWrite(central: CentralId, requestId: Int, execute: Boolean) = post { responder.onExecute(central, requestId, execute) }

        override fun onNotificationSent(central: CentralId, status: Int) = post { sender.onSent(central, status) }

        override fun onMtuChanged(central: CentralId, mtu: Int) = post { registry.setMtu(central, mtu) }
    }

    /** 플랫폼 스레드의 콜백을 모듈 스레드로 옮긴다. 닫힌 뒤의 콜백은 버린다. */
    private fun post(block: () -> Unit) {
        if (closed.get()) return
        scope.launch { if (!closed.get()) block() }
    }

    private suspend fun <T> command(block: suspend () -> T): T {
        // 수를 먼저 올린다. 검사 뒤에 올리면 그 사이 close 가 0 을 보고 실행기를 닫아, 호출자가 PERIPHERAL_CLOSED 대신 취소를 받는다.
        activeCommands.incrementAndGet()
        try {
            ensureOpen()
            return withContext(context) {
                ensureOpen()
                block()
            }
        } finally {
            activeCommands.decrementAndGet()
        }
    }

    private companion object {
        const val CLOSE_DRAIN_MILLIS = 2_000L
        const val DRAIN_POLL_MILLIS = 10L
    }

    /**
     * 정리 명령(stopAdvertising, removeService, removeAllServices). close 가 이미 광고 · 서비스를 정리했으므로
     * close 뒤에는 실패 없이 돌아온다(peripheral-api.md §4.2 · §5.2 "실패 없음").
     */
    private suspend fun cleanupCommand(block: suspend () -> Unit) {
        if (closed.get()) return
        try {
            command(block)
        } catch (e: BleException) {
            if (e.failure.code != PeripheralFailureCodes.PERIPHERAL_CLOSED) throw e
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw PeripheralFailures.exception(PeripheralFailureCodes.PERIPHERAL_CLOSED)
    }
}
