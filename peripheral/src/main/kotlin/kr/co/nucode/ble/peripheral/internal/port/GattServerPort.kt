package kr.co.nucode.ble.peripheral.internal.port

import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalService

/** GATT 서버 하나. 플랫폼 서버 객체와 기기 객체는 구현만 안다. 콜백은 플랫폼 스레드에서 온다. */
internal interface GattServerPort {
    fun open(callbacks: ServerCallbacks): OpenResult

    /** 멱등. 열린 서버가 없어도 던지지 않는다. */
    fun close()

    /** false 면 OS 가 등록을 받지 않았다. true 면 [ServerCallbacks.onServiceAdded] 가 온다. */
    fun addService(service: LocalService): Boolean

    fun removeService(uuid: BleUuid)

    fun clearServices()

    fun sendResponse(central: CentralId, requestId: Int, status: Int, offset: Int, value: ByteArray?)

    /** 0 이면 OS 가 받아들였고 [ServerCallbacks.onNotificationSent] 가 온다. API 32 이하의 false 는 [LEGACY_REJECTED]. */
    fun notify(central: CentralId, characteristic: LocalCharacteristicRef, value: ByteArray, confirm: Boolean): Int

    companion object {
        const val LEGACY_REJECTED = -1
    }
}

internal enum class OpenResult { Opened, AdapterUnavailable, PermissionDenied }

internal interface ServerCallbacks {
    fun onConnectionStateChange(central: CentralId, connected: Boolean)
    fun onServiceAdded(status: Int, serviceUuid: BleUuid)
    fun onCharacteristicReadRequest(central: CentralId, requestId: Int, offset: Int, characteristic: LocalCharacteristicRef)
    fun onCharacteristicWriteRequest(
        central: CentralId,
        requestId: Int,
        characteristic: LocalCharacteristicRef,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray,
    )
    fun onDescriptorReadRequest(central: CentralId, requestId: Int, offset: Int, characteristic: LocalCharacteristicRef, descriptor: BleUuid)
    fun onDescriptorWriteRequest(
        central: CentralId,
        requestId: Int,
        characteristic: LocalCharacteristicRef,
        descriptor: BleUuid,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray,
    )
    fun onExecuteWrite(central: CentralId, requestId: Int, execute: Boolean)
    fun onNotificationSent(central: CentralId, status: Int)
    fun onMtuChanged(central: CentralId, mtu: Int)
}
