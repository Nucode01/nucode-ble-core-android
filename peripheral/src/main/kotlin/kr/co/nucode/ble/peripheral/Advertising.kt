package kr.co.nucode.ble.peripheral

import java.util.Collections
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.BleUuid

/**
 * 광고 요청 하나. P1 은 Android legacy 광고(31바이트)다.
 *
 * - 크기는 시작 전에 모듈이 계산한다. 넘으면 `ADVERTISING_DATA_TOO_LARGE` 로 실패하고 잘라 내지 않는다.
 * - [includeDeviceName] 의 이름(폰 블루투스 이름)은 scan response 에 싣는다. 광고 본문 28바이트를 앱 데이터에 남기려는 것이다.
 *   이름이 scan response 31바이트를 넘으면 OS 가 실패를 알리고 `ADVERTISING_DATA_TOO_LARGE` 가 된다.
 *
 * @param connectable 접속을 받는 광고인지. 연결 가능이면 flags 3바이트가 들어가 본문이 28바이트로 준다.
 * @param manufacturerData 회사 ID(0..0xFFFF) → 바이트. 비콘은 앱이 여기에 만든다.
 * @param serviceData service UUID → 바이트.
 */
public class AdvertiseRequest(
    serviceUuids: List<BleUuid> = emptyList(),
    public val connectable: Boolean = true,
    public val includeDeviceName: Boolean = false,
    manufacturerData: Map<Int, ByteArray> = emptyMap(),
    serviceData: Map<BleUuid, ByteArray> = emptyMap(),
    public val includeTxPowerLevel: Boolean = false,
) {
    public val serviceUuids: List<BleUuid> = Collections.unmodifiableList(serviceUuids.toList())
    public val manufacturerData: Map<Int, ByteArray> =
        Collections.unmodifiableMap(LinkedHashMap(manufacturerData.mapValues { it.value.copyOf() }))
    public val serviceData: Map<BleUuid, ByteArray> =
        Collections.unmodifiableMap(LinkedHashMap(serviceData.mapValues { it.value.copyOf() }))

    init {
        require(manufacturerData.keys.all { it in 0..0xFFFF }) { "manufacturer id must be within 0..0xFFFF" }
    }

    override fun equals(other: Any?): Boolean =
        other is AdvertiseRequest &&
            serviceUuids == other.serviceUuids &&
            connectable == other.connectable &&
            includeDeviceName == other.includeDeviceName &&
            manufacturerData.contentEquals(other.manufacturerData) &&
            serviceData.contentEquals(other.serviceData) &&
            includeTxPowerLevel == other.includeTxPowerLevel

    override fun hashCode(): Int {
        var result = serviceUuids.hashCode()
        result = 31 * result + connectable.hashCode()
        result = 31 * result + includeDeviceName.hashCode()
        result = 31 * result + manufacturerData.contentHash()
        result = 31 * result + serviceData.contentHash()
        result = 31 * result + includeTxPowerLevel.hashCode()
        return result
    }

    override fun toString(): String =
        "AdvertiseRequest(serviceUuids=$serviceUuids, connectable=$connectable, includeDeviceName=$includeDeviceName, " +
            "manufacturerData=${manufacturerData.keys}, serviceData=${serviceData.keys}, includeTxPowerLevel=$includeTxPowerLevel)"
}

/** 광고 상태. 시작 중 상태는 없다. `startAdvertising` 이 OS 의 시작 알림까지 기다린다. */
public sealed interface AdvertisingState {
    /** 광고하지 않는다. [lastFailure] 는 마지막 광고가 실패로 끝났을 때의 원인이다. */
    public data class Idle(val lastFailure: BleFailure?) : AdvertisingState

    public data class Advertising(val request: AdvertiseRequest) : AdvertisingState
}

internal fun <K> Map<K, ByteArray>.contentEquals(other: Map<K, ByteArray>): Boolean =
    keys == other.keys && all { (key, value) -> value.contentEquals(other.getValue(key)) }

internal fun <K> Map<K, ByteArray>.contentHash(): Int =
    entries.sumOf { (key, value) -> (key?.hashCode() ?: 0) xor value.contentHashCode() }
