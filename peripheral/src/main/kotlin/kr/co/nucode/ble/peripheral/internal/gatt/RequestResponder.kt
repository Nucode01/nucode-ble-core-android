package kr.co.nucode.ble.peripheral.internal.gatt

import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.PeripheralEvent
import kr.co.nucode.ble.peripheral.internal.gatt.CentralRegistry.PrepareResult
import kr.co.nucode.ble.peripheral.internal.port.GattServerPort

/**
 * 받은 요청 하나에 답한다(D3 자동 응답). 상태를 들지 않고 [table] · [registry] 에 읽고 쓴다. 모듈 스레드에서만 불린다.
 * 프로토콜상 맞지 않는 요청은 오류로 답하고 [PeripheralEvent.ErrorResponded] 를 남긴다.
 */
internal class RequestResponder(
    private val port: GattServerPort,
    private val table: ServiceTable,
    private val registry: CentralRegistry,
    private val emit: (PeripheralEvent) -> Unit,
) {
    fun onRead(central: CentralId, requestId: Int, offset: Int, ref: LocalCharacteristicRef) {
        val definition = table.find(ref)
        if (definition == null || CharacteristicProperty.Read !in definition.properties) {
            return error(central, requestId, offset, ref, null, if (definition == null) ATTRIBUTE_NOT_FOUND else READ_NOT_PERMITTED)
        }
        val value = try {
            readValue(definition, central, offset, ref)
        } catch (_: Exception) {
            return error(central, requestId, offset, ref, null, UNLIKELY_ERROR)
        }
        if (offset > value.size) return error(central, requestId, offset, ref, null, INVALID_OFFSET)
        port.sendResponse(central, requestId, SUCCESS, offset, value.copyOfRange(offset, value.size))
        if (offset == 0) emit(PeripheralEvent.Read(central, ref))
    }

    /** onRead 는 offset 0 에서 부르고 캐시한다. offset 0 없이 이어 읽기가 먼저 오면 그때 부른다. */
    private fun readValue(definition: LocalCharacteristic, central: CentralId, offset: Int, ref: LocalCharacteristicRef): ByteArray {
        val supplier = definition.onRead ?: return table.valueFor(ref, central)
        if (offset > 0) registry.cachedRead(central, ref)?.let { return it }
        return supplier(central).copyOf().also { registry.cacheRead(central, ref, it) }
    }

    fun onWrite(
        central: CentralId,
        requestId: Int,
        ref: LocalCharacteristicRef,
        prepared: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray,
    ) {
        if (!table.hasProperty(ref, CharacteristicProperty.WriteWithResponse, CharacteristicProperty.WriteWithoutResponse)) {
            val status = if (table.find(ref) == null) ATTRIBUTE_NOT_FOUND else WRITE_NOT_PERMITTED
            return error(central, requestId, offset, ref, null, status, responseNeeded)
        }
        if (prepared) {
            val status = when (registry.appendPrepared(central, ref, offset, value, MAX_VALUE)) {
                PrepareResult.Appended -> SUCCESS
                PrepareResult.InvalidOffset -> INVALID_OFFSET
                PrepareResult.TooLong -> INVALID_ATTRIBUTE_LENGTH
                PrepareResult.UnknownCentral -> UNLIKELY_ERROR
            }
            if (status != SUCCESS) return error(central, requestId, offset, ref, null, status, responseNeeded)
            // Prepare Write 응답은 받은 조각을 그대로 되돌린다(ATT 규칙).
            if (responseNeeded) port.sendResponse(central, requestId, SUCCESS, offset, value)
            return
        }
        when {
            offset != 0 -> return error(central, requestId, offset, ref, null, INVALID_OFFSET, responseNeeded)
            value.size > MAX_VALUE -> return error(central, requestId, offset, ref, null, INVALID_ATTRIBUTE_LENGTH, responseNeeded)
        }
        table.storeWrite(ref, central, value)
        if (responseNeeded) port.sendResponse(central, requestId, SUCCESS, 0, null)
        emit(PeripheralEvent.Write(central, ref, value, withResponse = responseNeeded))
    }

    /** 실행이면 characteristic 마다 합친 값을 저장하고 사건 하나씩, 취소면 버린다. */
    fun onExecute(central: CentralId, requestId: Int, execute: Boolean) {
        val prepared = registry.takePrepared(central)
        if (execute) {
            prepared.forEach { (ref, value) ->
                if (table.find(ref) == null) return@forEach
                table.storeWrite(ref, central, value)
                emit(PeripheralEvent.Write(central, ref, value, withResponse = true))
            }
        }
        port.sendResponse(central, requestId, SUCCESS, 0, null)
    }

    fun onDescriptorRead(central: CentralId, requestId: Int, offset: Int, ref: LocalCharacteristicRef, descriptor: BleUuid) {
        val value = if (descriptor == CCCD) registry.cccd(central, ref) else table.descriptorValue(ref, descriptor)
        if (value == null) return error(central, requestId, offset, ref, descriptor, ATTRIBUTE_NOT_FOUND)
        if (offset > value.size) return error(central, requestId, offset, ref, descriptor, INVALID_OFFSET)
        port.sendResponse(central, requestId, SUCCESS, offset, value.copyOfRange(offset, value.size))
    }

    fun onDescriptorWrite(
        central: CentralId,
        requestId: Int,
        ref: LocalCharacteristicRef,
        descriptor: BleUuid,
        prepared: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray,
    ) {
        if (descriptor != CCCD) return error(central, requestId, offset, ref, descriptor, WRITE_NOT_PERMITTED, responseNeeded)
        if (prepared || offset != 0) return error(central, requestId, offset, ref, descriptor, REQUEST_NOT_SUPPORTED, responseNeeded)
        if (value.size != 2) return error(central, requestId, offset, ref, descriptor, INVALID_ATTRIBUTE_LENGTH, responseNeeded)
        val bits = value[0].toInt() and 0x03
        val notify = bits and 1 != 0 && table.hasProperty(ref, CharacteristicProperty.Notify)
        val indicate = bits and 2 != 0 && table.hasProperty(ref, CharacteristicProperty.Indicate)
        if (bits != 0 && !notify && !indicate) {
            return error(central, requestId, offset, ref, descriptor, CCCD_IMPROPERLY_CONFIGURED, responseNeeded)
        }
        val changed = registry.subscribe(central, ref, notify, indicate)
        if (responseNeeded) port.sendResponse(central, requestId, SUCCESS, 0, null)
        when (changed) {
            true -> emit(PeripheralEvent.Subscribed(central, ref))
            false -> emit(PeripheralEvent.Unsubscribed(central, ref))
            null -> Unit
        }
    }

    private fun error(
        central: CentralId,
        requestId: Int,
        offset: Int,
        ref: LocalCharacteristicRef?,
        descriptor: BleUuid?,
        status: Int,
        responseNeeded: Boolean = true,
    ) {
        if (responseNeeded) port.sendResponse(central, requestId, status, offset, null)
        emit(PeripheralEvent.ErrorResponded(central, ref, descriptor, status))
    }

    companion object {
        val CCCD = BleUuid(java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        const val MAX_VALUE = 512

        // ATT 오류 코드(Bluetooth Core Vol 3 Part F 3.4.1.1). Android BluetoothGatt 상수와 같은 값이다.
        const val SUCCESS = 0
        const val READ_NOT_PERMITTED = 0x02
        const val WRITE_NOT_PERMITTED = 0x03
        const val REQUEST_NOT_SUPPORTED = 0x06
        const val INVALID_OFFSET = 0x07
        const val ATTRIBUTE_NOT_FOUND = 0x0A
        const val INVALID_ATTRIBUTE_LENGTH = 0x0D
        const val UNLIKELY_ERROR = 0x0E
        const val CCCD_IMPROPERLY_CONFIGURED = 0xFD
    }
}
