package kr.co.nucode.ble.peripheral.contract

import java.util.UUID
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.CharacteristicProperty
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.LocalService

/** 서비스 정의 파일(contract/peripheral-role/README.md §서비스 정의 파일). [RoleReader] 가 검사를 마친 값만 만든다. */
internal class RoleGatt(
    val name: String,
    val services: Map<String, RoleServiceDef>,
    val characteristics: Map<String, RoleCharacteristicDef>,
) {
    fun localService(symbol: String): LocalService {
        val service = services.getValue(symbol)
        return LocalService(
            service.uuid,
            characteristics.values.filter { it.service == symbol }.map { c ->
                LocalCharacteristic(uuid = c.uuid, properties = c.properties, value = c.value)
            },
        )
    }

    fun ref(charSymbol: String): LocalCharacteristicRef {
        val c = characteristics.getValue(charSymbol)
        return LocalCharacteristicRef(services.getValue(c.service).uuid, c.uuid)
    }

    /** 기록에 쓰는 기호 이름. 정의에 없는 UUID 는 UUID 문자열 그대로 남긴다. */
    fun serviceSymbol(uuid: BleUuid): String = services.entries.firstOrNull { it.value.uuid == uuid }?.key ?: uuid.toString()

    fun charSymbol(ref: LocalCharacteristicRef): String =
        characteristics.entries.firstOrNull { (_, c) -> c.uuid == ref.characteristicUuid && services.getValue(c.service).uuid == ref.serviceUuid }
            ?.key ?: "${ref.serviceUuid}/${ref.characteristicUuid}"
}

internal class RoleServiceDef(val uuid: BleUuid, val advertiseOnly: Boolean)

internal class RoleCharacteristicDef(
    val service: String,
    val uuid: BleUuid,
    val properties: Set<CharacteristicProperty>,
    val value: ByteArray,
)

internal class RoleScenario(
    val id: String,
    val summary: String,
    val runsOn: List<String>,
    val platforms: List<String>,
    val gatt: RoleGatt,
    val steps: List<RoleStep>,
    val expect: Map<String, List<String>>,
)

internal sealed interface RoleStep {
    /** 폰 호출. [service] · [services] · [char] · [value] 는 그 호출이 쓰는 것만 있다. */
    data class Call(
        val name: String,
        val service: String? = null,
        val services: List<String> = emptyList(),
        val char: String? = null,
        val value: ByteArray? = null,
    ) : RoleStep

    data class Central(
        val name: String,
        val service: String? = null,
        val char: String? = null,
        val value: ByteArray? = null,
        val withResponse: Boolean = true,
        val timeoutMs: Long = RoleReader.SCAN_TIMEOUT_MS,
    ) : RoleStep

    data class AwaitIs(val lane: String, val pattern: String, val timeoutMs: Long) : RoleStep

    data class AwaitCount(val lane: String, val count: Int, val timeoutMs: Long) : RoleStep
}

/** 레인 이름과 `CONTRACT|…` 출력 순서(README §기록). */
internal object RoleLanes {
    const val RESULT = "result"
    const val ADVERTISING = "advertising"
    const val EVENTS = "events"
    const val SERVICES = "services"
    const val CENTRALS = "centrals"
    const val CENTRAL = "central"

    val ALL = listOf(RESULT, ADVERTISING, EVENTS, SERVICES, CENTRALS, CENTRAL)
    val AWAIT_IS = setOf(ADVERTISING, EVENTS, SERVICES, CENTRALS, CENTRAL)
    val AWAIT_COUNT = setOf(EVENTS, CENTRAL)

    /** 시작 값을 한 번 넣고 연속으로 같은 값은 합치는 값 레인. */
    val VALUE = setOf(ADVERTISING, SERVICES, CENTRALS)
}

/** `pattern` 값(상위 README §write): 바이트 n 개, i 번째는 i mod 256. */
internal fun patternBytes(n: Int): ByteArray = ByteArray(n) { it.toByte() }

internal fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it.toInt() and 0xFF) }

internal fun hexBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

internal fun bleUuid(text: String): BleUuid = BleUuid(UUID.fromString(text))
