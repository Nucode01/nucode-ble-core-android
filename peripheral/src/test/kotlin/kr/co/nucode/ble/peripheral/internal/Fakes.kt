package kr.co.nucode.ble.peripheral.internal

import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.internal.port.AdapterPort
import kr.co.nucode.ble.peripheral.internal.port.AdvertiseResult
import kr.co.nucode.ble.peripheral.internal.port.AdvertiserPort
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole
import kr.co.nucode.ble.peripheral.internal.port.StartCall

internal class FakeAdapterPort : AdapterPort {
    var value: AdapterState = AdapterState.Ready
    var roleValues: Map<PeripheralRole, AdapterState> = emptyMap()
    private var listener: (() -> Unit)? = null
    var listening = false

    /** 실제 드라이버처럼 권한을 on/off 보다 먼저 본다. */
    override fun observe(roles: Set<PeripheralRole>): AdapterState =
        roles.firstNotNullOfOrNull { roleValues[it] } ?: value

    override fun startListening(onChanged: () -> Unit) {
        listener = onChanged
        listening = true
    }

    override fun stopListening() {
        listening = false
    }

    /** 플랫폼 스레드의 브로드캐스트처럼 값만 바꾸고 알린다. */
    fun change(newValue: AdapterState) {
        value = newValue
        listener?.invoke()
    }
}

internal class FakeAdvertiser : AdvertiserPort {
    var nextCall: StartCall = StartCall.Accepted
    /** null 이면 결과를 보내지 않는다(시간 초과 시험). */
    var autoResult: AdvertiseResult? = AdvertiseResult.Started
    val started = mutableListOf<AdvertiseRequest>()
    var stops = 0
    var pendingResult: ((AdvertiseResult) -> Unit)? = null

    override fun start(request: AdvertiseRequest, onResult: (AdvertiseResult) -> Unit): StartCall {
        if (nextCall != StartCall.Accepted) return nextCall
        started += request
        pendingResult = onResult
        autoResult?.let(onResult)
        return StartCall.Accepted
    }

    override fun stop() {
        stops++
    }
}

internal class FakeGattServer : kr.co.nucode.ble.peripheral.internal.port.GattServerPort {
    class Response(val central: String, val requestId: Int, val status: Int, val offset: Int, val value: ByteArray?)
    class Sent(val central: String, val characteristic: kr.co.nucode.ble.peripheral.LocalCharacteristicRef, val value: ByteArray, val confirm: Boolean)

    var callbacks: kr.co.nucode.ble.peripheral.internal.port.ServerCallbacks? = null
    var openResult = kr.co.nucode.ble.peripheral.internal.port.OpenResult.Opened
    var opens = 0
    var closes = 0
    var addAccepted = true
    /** null 이면 onServiceAdded 를 보내지 않는다. */
    var addStatus: Int? = 0
    val added = mutableListOf<kr.co.nucode.ble.BleUuid>()
    val removed = mutableListOf<kr.co.nucode.ble.BleUuid>()
    var clears = 0
    val responses = mutableListOf<Response>()
    val sent = mutableListOf<Sent>()
    var notifyCode = 0
    /** null 이면 onNotificationSent 를 보내지 않는다. */
    var sentStatus: Int? = 0

    override fun open(callbacks: kr.co.nucode.ble.peripheral.internal.port.ServerCallbacks): kr.co.nucode.ble.peripheral.internal.port.OpenResult {
        opens++
        if (openResult == kr.co.nucode.ble.peripheral.internal.port.OpenResult.Opened) this.callbacks = callbacks
        return openResult
    }

    override fun close() {
        closes++
    }

    override fun addService(service: kr.co.nucode.ble.peripheral.LocalService): Boolean {
        if (!addAccepted) return false
        added += service.uuid
        addStatus?.let { callbacks?.onServiceAdded(it, service.uuid) }
        return true
    }

    override fun removeService(uuid: kr.co.nucode.ble.BleUuid) {
        removed += uuid
    }

    override fun clearServices() {
        clears++
    }

    override fun sendResponse(central: kr.co.nucode.ble.peripheral.CentralId, requestId: Int, status: Int, offset: Int, value: ByteArray?) {
        responses += Response(central.value, requestId, status, offset, value)
    }

    override fun notify(
        central: kr.co.nucode.ble.peripheral.CentralId,
        characteristic: kr.co.nucode.ble.peripheral.LocalCharacteristicRef,
        value: ByteArray,
        confirm: Boolean,
    ): Int {
        if (notifyCode != 0) return notifyCode
        sent += Sent(central.value, characteristic, value, confirm)
        sentStatus?.let { callbacks?.onNotificationSent(central, it) }
        return 0
    }
}
