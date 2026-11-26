package kr.co.nucode.ble.peripheral.contract

import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.internal.port.AdvertiseResult
import kr.co.nucode.ble.peripheral.internal.port.AdvertiserPort
import kr.co.nucode.ble.peripheral.internal.port.GattServerPort
import kr.co.nucode.ble.peripheral.internal.port.OpenResult
import kr.co.nucode.ble.peripheral.internal.port.ServerCallbacks
import kr.co.nucode.ble.peripheral.internal.port.StartCall

/**
 * sim 의 가짜 플랫폼(README §실행 `sim`). 모듈의 포트 아래에서 OS 광고 · GATT 서버 노릇을 하고,
 * [SimCentral] 이 그 위에서 상대 central 노릇을 한다. 상대 central 은 [ServerCallbacks] 로만 요청을 넣는다.
 *
 * 흉내 내는 OS 동작: 광고는 시작 요청 즉시 시작된다. 등록 · 알림 보냄 콜백은 성공(0)이다.
 * 읽기 응답은 offset 부터의 값을 받고 ATT MTU 23 에 맞춰 22바이트씩 잘라 central 이 이어 읽는다.
 * 흉내 내지 않는 것(긴 쓰기, MTU 교환, 권한 거절)은 단계가 오면 러너 오류로 끝낸다.
 */
internal class SimAdvertiser : AdvertiserPort {
    val advertising = MutableStateFlow<AdvertiseRequest?>(null)

    override fun start(request: AdvertiseRequest, onResult: (AdvertiseResult) -> Unit): StartCall {
        advertising.value = request
        onResult(AdvertiseResult.Started)
        return StartCall.Accepted
    }

    override fun stop() {
        advertising.value = null
    }
}

internal class SimServer : GattServerPort {
    var callbacks: ServerCallbacks? = null
        private set

    /** OS GATT 데이터베이스. central 이 서비스 탐색으로 보는 것이다. */
    val database = LinkedHashMap<BleUuid, LocalService>()
    var central: SimCentral? = null

    private val responses = HashMap<Int, CompletableDeferred<Pair<Int, ByteArray?>>>()

    override fun open(callbacks: ServerCallbacks): OpenResult {
        this.callbacks = callbacks
        return OpenResult.Opened
    }

    override fun close() {
        callbacks = null
        database.clear()
    }

    override fun addService(service: LocalService): Boolean {
        database[service.uuid] = service
        callbacks?.onServiceAdded(0, service.uuid)
        return true
    }

    override fun removeService(uuid: BleUuid) {
        database.remove(uuid)
    }

    override fun clearServices() {
        database.clear()
    }

    fun expectResponse(requestId: Int): CompletableDeferred<Pair<Int, ByteArray?>> =
        CompletableDeferred<Pair<Int, ByteArray?>>().also { synchronized(responses) { responses[requestId] = it } }

    override fun sendResponse(central: CentralId, requestId: Int, status: Int, offset: Int, value: ByteArray?) {
        synchronized(responses) { responses.remove(requestId) }?.complete(status to value)
    }

    override fun notify(central: CentralId, characteristic: LocalCharacteristicRef, value: ByteArray, confirm: Boolean): Int {
        this.central?.deliver(central, characteristic)
        callbacks?.onNotificationSent(central, 0)
        return 0
    }
}

internal class SimCentral(private val advertiser: SimAdvertiser, private val server: SimServer) : RoleCentral {
    override var onNotification: ((LocalCharacteristicRef) -> Unit)? = null

    private val id = CentralId("C0:FF:EE:00:00:01")
    private val requestIds = AtomicInteger(1)
    private var found = false
    private var connected = false
    private val subscribed = mutableSetOf<LocalCharacteristicRef>()

    init {
        server.central = this
    }

    override suspend fun scan(service: BleUuid, timeoutMs: Long): Boolean {
        val hit = withTimeoutOrNull(timeoutMs) { advertiser.advertising.first { it != null && service in it.serviceUuids } }
        if (hit != null) found = true
        return hit != null
    }

    override suspend fun connect() {
        check(found) { "sim: scan ok 없이 connect" }
        check(advertiser.advertising.value?.connectable == true) { "sim: 연결 가능 광고가 없을 때의 connect 는 흉내 내지 않는다" }
        connected = true
        server.callbacks?.onConnectionStateChange(id, true)
    }

    override suspend fun disconnect() {
        if (!connected) return
        connected = false
        subscribed.clear()
        server.callbacks?.onConnectionStateChange(id, false)
    }

    override suspend fun read(ref: LocalCharacteristicRef): ByteArray {
        find(ref)
        var out = ByteArray(0)
        while (true) {
            val (status, value) = request { rid -> onCharacteristicReadRequest(id, rid, out.size, ref) }
            if (status != 0) throw RoleCentralFailure("GATT_STATUS_FAILED", "status $status")
            val chunk = (value ?: ByteArray(0)).let { it.copyOf(minOf(it.size, READ_CHUNK)) }
            out += chunk
            if (chunk.size < READ_CHUNK) return out
        }
    }

    override suspend fun write(ref: LocalCharacteristicRef, value: ByteArray, withResponse: Boolean) {
        find(ref)
        check(value.size <= WRITE_MAX) { "sim: ${value.size}바이트 쓰기(긴 쓰기 · 나누기)는 흉내 내지 않는다" }
        if (!withResponse) {
            server.callbacks?.onCharacteristicWriteRequest(id, requestIds.getAndIncrement(), ref, false, false, 0, value)
            return
        }
        val (status, _) = request { rid -> onCharacteristicWriteRequest(id, rid, ref, false, true, 0, value) }
        if (status != 0) throw RoleCentralFailure("GATT_STATUS_FAILED", "status $status")
    }

    override suspend fun subscribe(ref: LocalCharacteristicRef) {
        val c = find(ref)
        val value = when {
            CharacteristicProperty.Notify in c -> byteArrayOf(1, 0)
            CharacteristicProperty.Indicate in c -> byteArrayOf(2, 0)
            else -> error("sim: notify · indicate 없는 characteristic 구독은 흉내 내지 않는다")
        }
        writeCccd(ref, value)
        subscribed += ref
    }

    override suspend fun unsubscribe(ref: LocalCharacteristicRef) {
        find(ref)
        writeCccd(ref, byteArrayOf(0, 0))
        subscribed -= ref
    }

    /** 서버가 보낸 알림. 이 central 이 연결돼 있고 구독한 것만 받는다. */
    fun deliver(to: CentralId, ref: LocalCharacteristicRef) {
        if (to == id && connected && ref in subscribed) onNotification?.invoke(ref)
    }

    private suspend fun writeCccd(ref: LocalCharacteristicRef, value: ByteArray) {
        val (status, _) = request { rid -> onDescriptorWriteRequest(id, rid, ref, CCCD, false, true, 0, value) }
        if (status != 0) throw RoleCentralFailure("GATT_STATUS_FAILED", "status $status")
    }

    /** 서비스 탐색 결과에서 characteristic 을 찾는다. ble-core 처럼 없으면 CHARACTERISTIC_NOT_FOUND. */
    private fun find(ref: LocalCharacteristicRef): Set<CharacteristicProperty> {
        if (!connected) throw RoleCentralFailure("NOT_CONNECTED")
        val c = server.database[ref.serviceUuid]?.characteristics?.firstOrNull { it.uuid == ref.characteristicUuid }
            ?: throw RoleCentralFailure("CHARACTERISTIC_NOT_FOUND")
        return c.properties
    }

    private suspend fun request(send: ServerCallbacks.(Int) -> Unit): Pair<Int, ByteArray?> {
        val callbacks = server.callbacks ?: throw RoleCentralFailure("NOT_CONNECTED", "서버가 닫혔다")
        val rid = requestIds.getAndIncrement()
        val response = server.expectResponse(rid)
        callbacks.send(rid)
        return withTimeoutOrNull(RESPONSE_TIMEOUT_MS) { response.await() } ?: throw RoleCentralFailure("OPERATION_TIMEOUT")
    }

    private companion object {
        /** ATT MTU 23 의 읽기 응답 한 번(MTU-1). */
        const val READ_CHUNK = 22

        /** ATT MTU 23 의 쓰기 한 번(MTU-3). */
        const val WRITE_MAX = 20
        const val RESPONSE_TIMEOUT_MS = 5_000L
        val CCCD = BleUuid(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
    }
}
