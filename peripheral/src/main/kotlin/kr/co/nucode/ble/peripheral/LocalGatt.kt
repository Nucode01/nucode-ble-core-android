package kr.co.nucode.ble.peripheral

import java.util.Collections
import java.util.UUID
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty

/** 앱이 여는 서비스 하나. 같은 UUID 서비스는 두 번 등록하지 못한다. 바꾸려면 지우고 다시 등록한다. */
public class LocalService(
    public val uuid: BleUuid,
    characteristics: List<LocalCharacteristic>,
) {
    public val characteristics: List<LocalCharacteristic> = Collections.unmodifiableList(characteristics.toList())

    override fun equals(other: Any?): Boolean =
        other is LocalService && uuid == other.uuid && characteristics == other.characteristics

    override fun hashCode(): Int = 31 * uuid.hashCode() + characteristics.hashCode()

    override fun toString(): String = "LocalService(uuid=$uuid, characteristics=$characteristics)"
}

/**
 * 서비스 안의 characteristic 하나. 한 서비스 안에서 같은 UUID 는 두 번 쓰지 못한다.
 *
 * 권한은 [properties] 와 [readSecurity] · [writeSecurity] 에서 정한다: Read 가 있으면 읽기, Write 둘 중 하나가 있으면 쓰기.
 * 해당 속성이 없는 쪽의 보안 값은 무시한다. `Encrypted` 접근에 필요한 페어링은 OS 가 하고, 거절은 앱 콜백 전에 OS 가 답해 [BlePeripheral.events] 에 남지 않는다.
 * Notify · Indicate 가 있으면 모듈이 구독용 CCCD(0x2902)를 붙이고 [subscribeSecurity] 로 그 읽기 · 쓰기 권한을 정한다. 앱은 CCCD 를 넣지 않는다.
 * 읽기만 `Encrypted` 면 페어링하지 않은 central 도 구독해 알림으로 값을 받는다. 민감한 값이면 세 보안 값을 모두 `Encrypted` 로 둔다.
 *
 * @param value 처음 값. 512바이트를 넘지 못한다.
 * @param onRead 읽기 값 공급 함수. 모듈 스레드에서 동기로 불리므로 빨리 돌아와야 한다. central 마다 offset 0 읽기에서 부르고
 *   이어지는 offset 읽기는 그 값을 쓴다. 돌려준 값은 그 읽기에만 쓰고 저장된 값을 바꾸지 않는다. 던지면 오류로 답한다.
 */
public class LocalCharacteristic(
    public val uuid: BleUuid,
    properties: Set<CharacteristicProperty>,
    value: ByteArray = ByteArray(0),
    public val valueScope: ValueScope = ValueScope.Shared,
    public val onRead: ((CentralId) -> ByteArray)? = null,
    descriptors: List<LocalDescriptor> = emptyList(),
    public val readSecurity: AttributeSecurity = AttributeSecurity.Open,
    public val writeSecurity: AttributeSecurity = AttributeSecurity.Open,
    public val subscribeSecurity: AttributeSecurity = AttributeSecurity.Open,
) {
    public val properties: Set<CharacteristicProperty> = Collections.unmodifiableSet(properties.toSet())
    public val descriptors: List<LocalDescriptor> = Collections.unmodifiableList(descriptors.toList())
    private val initial: ByteArray = value.copyOf()

    /** 처음 값의 사본. */
    public val value: ByteArray get() = initial.copyOf()

    init {
        require(value.size <= MAX_ATTRIBUTE_BYTES) { "value must be at most $MAX_ATTRIBUTE_BYTES bytes" }
    }

    override fun equals(other: Any?): Boolean =
        other is LocalCharacteristic &&
            uuid == other.uuid &&
            properties == other.properties &&
            initial.contentEquals(other.initial) &&
            valueScope == other.valueScope &&
            onRead === other.onRead &&
            descriptors == other.descriptors &&
            readSecurity == other.readSecurity &&
            writeSecurity == other.writeSecurity &&
            subscribeSecurity == other.subscribeSecurity

    override fun hashCode(): Int {
        var result = uuid.hashCode()
        result = 31 * result + properties.hashCode()
        result = 31 * result + initial.contentHashCode()
        result = 31 * result + valueScope.hashCode()
        result = 31 * result + System.identityHashCode(onRead)
        result = 31 * result + descriptors.hashCode()
        result = 31 * result + readSecurity.hashCode()
        result = 31 * result + writeSecurity.hashCode()
        result = 31 * result + subscribeSecurity.hashCode()
        return result
    }

    override fun toString(): String =
        "LocalCharacteristic(uuid=$uuid, properties=$properties, value=${initial.size}B, valueScope=$valueScope, " +
            "onRead=${onRead != null}, descriptors=$descriptors, readSecurity=$readSecurity, writeSecurity=$writeSecurity, subscribeSecurity=$subscribeSecurity)"

    public companion object {
        /** ATT 속성 값 최대 길이. */
        public const val MAX_ATTRIBUTE_BYTES: Int = 512
    }
}

/**
 * 고정 값 descriptor. iOS 가 사용자 설명(0x2901)과 형식(0x2904)만 허용하므로 이 둘만 등록된다.
 * 다른 UUID 는 `addService` 가 `UNSUPPORTED_DESCRIPTOR` 로 거절한다. 읽기만 되고, 쓰기 요청에는 모듈이 쓰기 불가로 답한다.
 */
public class LocalDescriptor(
    public val uuid: BleUuid,
    value: ByteArray,
) {
    private val fixed: ByteArray = value.copyOf()
    public val value: ByteArray get() = fixed.copyOf()

    override fun equals(other: Any?): Boolean =
        other is LocalDescriptor && uuid == other.uuid && fixed.contentEquals(other.fixed)

    override fun hashCode(): Int = 31 * uuid.hashCode() + fixed.contentHashCode()

    override fun toString(): String = "LocalDescriptor(uuid=$uuid, value=${fixed.size}B)"

    public companion object {
        public val USER_DESCRIPTION_UUID: BleUuid = BleUuid(UUID.fromString("00002901-0000-1000-8000-00805f9b34fb"))
        public val PRESENTATION_FORMAT_UUID: BleUuid = BleUuid(UUID.fromString("00002904-0000-1000-8000-00805f9b34fb"))

        public fun userDescription(text: String): LocalDescriptor = LocalDescriptor(USER_DESCRIPTION_UUID, text.encodeToByteArray())

        /** 0x2904 값 7바이트(형식, 지수, 단위, namespace, 설명). */
        public fun presentationFormat(value: ByteArray): LocalDescriptor = LocalDescriptor(PRESENTATION_FORMAT_UUID, value)
    }
}

/** 값을 누가 같이 쓰는가. */
public enum class ValueScope {
    /** 모든 central 이 값 하나를 같이 쓴다. 기본값이다. */
    Shared,

    /** central 마다 자기 사본. 목록에 들어올 때 그때의 기본값으로 만들고 빠질 때 지운다. Android 는 다시 접속하면 새 사본이다. */
    PerCentral,
}

/** characteristic 읽기 · 쓰기에 필요한 링크 보안. MITM 인증 수준은 iOS 에 없어 두지 않는다. */
public enum class AttributeSecurity {
    /** 암호화 없이 허용한다. 기본값이다. */
    Open,

    /** 암호화된 링크에서만 허용한다. 페어링하지 않은 central 의 접근에는 OS 가 페어링을 요청한다. */
    Encrypted,
}

/** 등록한 characteristic 참조. 서비스 UUID 와 characteristic UUID 로 하나로 정해진다. */
public class LocalCharacteristicRef(
    public val serviceUuid: BleUuid,
    public val characteristicUuid: BleUuid,
) {
    override fun equals(other: Any?): Boolean =
        other is LocalCharacteristicRef && serviceUuid == other.serviceUuid && characteristicUuid == other.characteristicUuid

    override fun hashCode(): Int = 31 * serviceUuid.hashCode() + characteristicUuid.hashCode()

    override fun toString(): String = "LocalCharacteristicRef(${serviceUuid.value}/${characteristicUuid.value})"
}
