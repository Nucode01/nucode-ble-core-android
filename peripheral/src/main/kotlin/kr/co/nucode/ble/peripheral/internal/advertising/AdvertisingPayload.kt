package kr.co.nucode.ble.peripheral.internal.advertising

import java.util.UUID
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.peripheral.AdvertiseRequest

/**
 * legacy 광고 본문 크기 계산. AOSP `BluetoothLeAdvertiser.totalBytes` 와 같은 규칙이다:
 * 연결 가능이면 flags 3바이트, 필드마다 헤더 2바이트, manufacturer data 는 회사 ID 2바이트,
 * service UUID 는 16 · 32 · 128비트 크기별로 한 필드씩. 이름은 scan response 에 실으므로 세지 않는다.
 */
internal object AdvertisingPayload {
    const val LEGACY_MAX_BYTES = 31
    private const val FLAGS_BYTES = 3
    private const val FIELD_HEADER_BYTES = 2
    private const val COMPANY_ID_BYTES = 2
    private const val TX_POWER_BYTES = 1

    private const val BASE_UUID_LSB = -0x7fffff7fa064cb05L // 0x800000805F9B34FB
    private const val BASE_UUID_MSB_LOW = 0x1000L

    fun advertiseDataBytes(request: AdvertiseRequest): Int {
        var size = if (request.connectable) FLAGS_BYTES else 0
        request.serviceUuids.groupBy { uuidBytes(it) }.forEach { (length, uuids) ->
            size += FIELD_HEADER_BYTES + length * uuids.size
        }
        request.serviceData.forEach { (uuid, data) -> size += FIELD_HEADER_BYTES + uuidBytes(uuid) + data.size }
        request.manufacturerData.values.forEach { data -> size += FIELD_HEADER_BYTES + COMPANY_ID_BYTES + data.size }
        if (request.includeTxPowerLevel) size += FIELD_HEADER_BYTES + TX_POWER_BYTES
        return size
    }

    fun fits(request: AdvertiseRequest): Boolean = advertiseDataBytes(request) <= LEGACY_MAX_BYTES

    /** Bluetooth 기본 UUID 위의 값이면 16비트나 32비트로 줄여 싣는다(AOSP `BluetoothUuid.uuidToBytes`). */
    fun uuidBytes(uuid: BleUuid): Int {
        val value: UUID = uuid.value
        if (value.leastSignificantBits != BASE_UUID_LSB || (value.mostSignificantBits and 0xFFFFFFFFL) != BASE_UUID_MSB_LOW) return 16
        val shortValue = value.mostSignificantBits ushr 32
        return if (shortValue <= 0xFFFF) 2 else 4
    }
}
