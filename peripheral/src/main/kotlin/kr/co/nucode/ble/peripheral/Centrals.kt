package kr.co.nucode.ble.peripheral

import java.util.Collections
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.BleUuid

/** central 식별자. Android 는 기기 주소다. 랜덤 주소 central 은 다시 접속하면 다른 값이 된다. */
@JvmInline
public value class CentralId(public val value: String)

/**
 * 모듈이 아는 central. Android 는 이 폰과 BLE 로 연결된 모든 기기다(Nordic Android-BLE-Library 와 같음).
 * 이 폰이 central 로 연결한 기기도 들어간다. 목록은 서버가 열린 뒤(첫 `addService`)의 연결 콜백으로 채운다.
 *
 * @param maxNotifyLength 알림 한 번에 보낼 수 있는 최대 바이트(MTU-3). MTU 를 받기 전에는 20.
 */
public class KnownCentral(
    public val id: CentralId,
    subscriptions: Set<LocalCharacteristicRef>,
    public val maxNotifyLength: Int,
) {
    public val subscriptions: Set<LocalCharacteristicRef> = Collections.unmodifiableSet(subscriptions.toSet())

    override fun equals(other: Any?): Boolean =
        other is KnownCentral && id == other.id && subscriptions == other.subscriptions && maxNotifyLength == other.maxNotifyLength

    override fun hashCode(): Int = (31 * id.hashCode() + subscriptions.hashCode()) * 31 + maxNotifyLength

    override fun toString(): String = "KnownCentral(id=${id.value}, subscriptions=$subscriptions, maxNotifyLength=$maxNotifyLength)"
}

/** `notify` 결과. "보냄"은 OS 가 보낼 대기열에 받아들였다는 뜻이다(Android `onNotificationSent`). 상대가 받았다는 뜻이 아니다. */
public class NotifyResult(
    sentTo: List<CentralId>,
    failed: Map<CentralId, BleFailure>,
) {
    public val sentTo: List<CentralId> = Collections.unmodifiableList(sentTo.toList())
    public val failed: Map<CentralId, BleFailure> = Collections.unmodifiableMap(LinkedHashMap(failed))

    override fun equals(other: Any?): Boolean = other is NotifyResult && sentTo == other.sentTo && failed == other.failed

    override fun hashCode(): Int = 31 * sentTo.hashCode() + failed.hashCode()

    override fun toString(): String = "NotifyResult(sentTo=$sentTo, failed=${failed.mapValues { it.value.code.value }})"
}

/** 받은 요청과 서버 사건의 기록. 기록용이고 버퍼가 차면 버려질 수 있다. 상태는 [BlePeripheral.centrals] 와 [BlePeripheral.services] 로 본다. */
public sealed interface PeripheralEvent {
    /** Android 전용. */
    public data class Connected(val central: CentralId) : PeripheralEvent

    /** Android 전용. 끊김 콜백이나 블루투스 꺼짐. */
    public data class Disconnected(val central: CentralId) : PeripheralEvent

    /** offset 0 읽기마다 한 번. */
    public data class Read(val central: CentralId, val characteristic: LocalCharacteristicRef) : PeripheralEvent

    /** 저장된 쓰기. 긴 쓰기는 실행 때 characteristic 마다 하나. [withResponse] 는 Android 전용(iOS 사건에는 없다, A7). */
    public class Write(
        public val central: CentralId,
        public val characteristic: LocalCharacteristicRef,
        value: ByteArray,
        public val withResponse: Boolean,
    ) : PeripheralEvent {
        private val bytes = value.copyOf()
        public val value: ByteArray get() = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            other is Write && central == other.central && characteristic == other.characteristic &&
                bytes.contentEquals(other.bytes) && withResponse == other.withResponse

        override fun hashCode(): Int =
            ((31 * central.hashCode() + characteristic.hashCode()) * 31 + bytes.contentHashCode()) * 31 + withResponse.hashCode()

        override fun toString(): String =
            "Write(central=${central.value}, characteristic=$characteristic, value=${bytes.size}B, withResponse=$withResponse)"
    }

    public data class Subscribed(val central: CentralId, val characteristic: LocalCharacteristicRef) : PeripheralEvent

    public data class Unsubscribed(val central: CentralId, val characteristic: LocalCharacteristicRef) : PeripheralEvent

    /**
     * 모듈이 프로토콜상 맞지 않는 요청에 오류로 답했다(속성에 없는 동작, 범위 밖 offset, 512바이트 초과, 고정 descriptor 쓰기, onRead 예외).
     * [descriptor] 는 descriptor 요청일 때만 있다. [status] 는 Android GATT status 다.
     */
    public data class ErrorResponded(
        val central: CentralId,
        val characteristic: LocalCharacteristicRef?,
        val descriptor: BleUuid?,
        val status: Int,
    ) : PeripheralEvent

    /** 블루투스가 다시 켜진 뒤 서비스를 다시 올리지 못했다. 그 서비스는 [BlePeripheral.services] 에서 빠진다. */
    public data class ServiceRestoreFailed(val serviceUuid: BleUuid, val failure: BleFailure) : PeripheralEvent
}
