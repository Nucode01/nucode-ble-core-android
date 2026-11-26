package kr.co.nucode.ble.peripheral.internal.gatt

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalDescriptor
import kr.co.nucode.ble.peripheral.LocalService
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.ValueScope
import kr.co.nucode.ble.peripheral.internal.PeripheralFailures

/**
 * 등록한 서비스 정의와 characteristic 값의 소유자. 모듈 스레드에서만 불린다.
 * Shared 값은 하나, PerCentral 은 기본값 하나와 central 마다 사본. 사본은 central 이 목록에 들어올 때 기본값으로 만들고 빠질 때 지운다.
 */
internal class ServiceTable {
    private val _services = MutableStateFlow<List<LocalService>>(emptyList())
    val services: StateFlow<List<LocalService>> = _services.asStateFlow()

    private val definitions = LinkedHashMap<LocalCharacteristicRef, LocalCharacteristic>()
    private val values = HashMap<LocalCharacteristicRef, ByteArray>()
    private val copies = HashMap<CentralId, HashMap<LocalCharacteristicRef, ByteArray>>()

    /** 등록 전 검사. 문제가 없으면 null. */
    fun validate(service: LocalService): BleFailure? {
        if (_services.value.any { it.uuid == service.uuid }) {
            return PeripheralFailures.of(PeripheralFailureCodes.DUPLICATE_LOCAL_ATTRIBUTE, message = "service ${service.uuid.value}")
        }
        val duplicated = service.characteristics.groupBy { it.uuid }.filterValues { it.size > 1 }.keys
        if (duplicated.isNotEmpty()) {
            return PeripheralFailures.of(PeripheralFailureCodes.DUPLICATE_LOCAL_ATTRIBUTE, message = "characteristic ${duplicated.first().value}")
        }
        val unsupported = service.characteristics.flatMap { it.descriptors }.firstOrNull { it.uuid !in SUPPORTED_DESCRIPTORS }
        if (unsupported != null) {
            return PeripheralFailures.of(PeripheralFailureCodes.UNSUPPORTED_DESCRIPTOR, message = "descriptor ${unsupported.uuid.value}")
        }
        return null
    }

    fun define(service: LocalService, centrals: Collection<CentralId>) {
        service.characteristics.forEach { characteristic ->
            val ref = LocalCharacteristicRef(service.uuid, characteristic.uuid)
            definitions[ref] = characteristic
            values[ref] = characteristic.value
            if (characteristic.valueScope == ValueScope.PerCentral) {
                centrals.forEach { copies.getOrPut(it) { HashMap() }[ref] = characteristic.value }
            }
        }
        _services.value = _services.value + service
    }

    /** 지운 서비스의 참조 목록. 없던 서비스면 빈 목록. */
    fun remove(uuid: BleUuid): List<LocalCharacteristicRef> {
        val service = _services.value.firstOrNull { it.uuid == uuid } ?: return emptyList()
        val refs = service.characteristics.map { LocalCharacteristicRef(uuid, it.uuid) }
        refs.forEach { ref ->
            definitions.remove(ref)
            values.remove(ref)
            copies.values.forEach { it.remove(ref) }
        }
        _services.value = _services.value - service
        return refs
    }

    fun clear() {
        definitions.clear()
        values.clear()
        copies.clear()
        _services.value = emptyList()
    }

    fun find(ref: LocalCharacteristicRef): LocalCharacteristic? = definitions[ref]

    fun hasProperty(ref: LocalCharacteristicRef, vararg any: CharacteristicProperty): Boolean =
        definitions[ref]?.properties?.any { it in any } == true

    fun descriptorValue(ref: LocalCharacteristicRef, uuid: BleUuid): ByteArray? =
        definitions[ref]?.descriptors?.firstOrNull { it.uuid == uuid }?.value

    /** [central] 이 읽을 저장 값. */
    fun valueFor(ref: LocalCharacteristicRef, central: CentralId): ByteArray {
        val definition = definitions.getValue(ref)
        return if (definition.valueScope == ValueScope.PerCentral) {
            copies[central]?.get(ref) ?: values.getValue(ref)
        } else {
            values.getValue(ref)
        }
    }

    /** central 의 쓰기를 저장한다. PerCentral 이면 그 central 의 사본에 쓴다. */
    fun storeWrite(ref: LocalCharacteristicRef, central: CentralId, value: ByteArray) {
        if (definitions.getValue(ref).valueScope == ValueScope.PerCentral) {
            copies.getOrPut(central) { HashMap() }[ref] = value.copyOf()
        } else {
            values[ref] = value.copyOf()
        }
    }

    /** 앱의 값 바꾸기. [central] 이 null 이면 기본값과 모든 사본. 검사는 호출자가 먼저 한다. */
    fun set(ref: LocalCharacteristicRef, value: ByteArray, central: CentralId?) {
        if (central != null) {
            copies.getOrPut(central) { HashMap() }[ref] = value.copyOf()
            return
        }
        values[ref] = value.copyOf()
        copies.values.forEach { perCentral -> if (ref in perCentral) perCentral[ref] = value.copyOf() }
    }

    fun join(central: CentralId) {
        val perCentral = copies.getOrPut(central) { HashMap() }
        definitions.filterValues { it.valueScope == ValueScope.PerCentral }.keys.forEach { ref -> perCentral[ref] = values.getValue(ref).copyOf() }
    }

    fun leave(central: CentralId) {
        copies.remove(central)
    }

    companion object {
        val SUPPORTED_DESCRIPTORS = setOf(LocalDescriptor.USER_DESCRIPTION_UUID, LocalDescriptor.PRESENTATION_FORMAT_UUID)
    }
}
