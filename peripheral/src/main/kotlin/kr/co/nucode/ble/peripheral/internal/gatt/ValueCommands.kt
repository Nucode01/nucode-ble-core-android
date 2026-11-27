package kr.co.nucode.ble.peripheral.internal.gatt

import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.CentralId
import kr.co.nucode.ble.peripheral.LocalCharacteristic
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef
import kr.co.nucode.ble.peripheral.NotifyResult
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.ValueScope
import kr.co.nucode.ble.peripheral.internal.PeripheralFailures

/**
 * 앱의 setValue · notify 명령 하나를 처리한다. 상태를 들지 않는다. 모듈 스레드에서만 불린다.
 * 검사 순서(peripheral-api.md §5.5): 참조 → 범위 → 길이(512, 대상의 maxNotifyLength) → 지정 central 목록 · 구독 → 값 바꾸기 → 보내기.
 */
internal class ValueCommands(
    private val table: ServiceTable,
    private val registry: CentralRegistry,
    private val sender: NotifySender,
) {
    fun setValue(ref: LocalCharacteristicRef, value: ByteArray, central: CentralId?) {
        resolve(ref, value, central)
        if (central != null && !registry.contains(central)) throw PeripheralFailures.exception(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED)
        table.set(ref, value, central)
    }

    suspend fun notify(ref: LocalCharacteristicRef, value: ByteArray, central: CentralId?): NotifyResult {
        resolve(ref, value, central)
        val targets = if (central == null) registry.subscribers(ref) else listOf(central).filter { registry.isSubscribed(it, ref) }
        val tooLong = targets.firstOrNull { value.size > registry.maxNotifyLength(it) }
        if (tooLong != null) {
            throw PeripheralFailures.exception(
                FailureCode.PAYLOAD_TOO_LARGE,
                message = "${value.size} bytes > maxNotifyLength ${registry.maxNotifyLength(tooLong)} of ${tooLong.value}",
            )
        }
        if (central != null) {
            if (!registry.contains(central)) throw PeripheralFailures.exception(PeripheralFailureCodes.CENTRAL_NOT_CONNECTED)
            if (targets.isEmpty()) throw PeripheralFailures.exception(PeripheralFailureCodes.NOT_SUBSCRIBED)
        }
        if (targets.isEmpty()) {
            table.set(ref, value, central)
            return NotifyResult(emptyList(), emptyMap())
        }
        // 값은 차례가 왔을 때 바꾼다. 앞 알림을 기다리는 동안 읽기가 보낼 값을 먼저 보지 않게 한다.
        val batch = targets.map { NotifySender.Target(it, confirm = registry.usesIndicate(it, ref)) }
        return sender.send(ref, value, batch, stillSubscribed = { registry.isSubscribed(it, ref) }) {
            if (table.find(ref) != null) table.set(ref, value, central)
        }
    }

    private fun resolve(ref: LocalCharacteristicRef, value: ByteArray, central: CentralId?): LocalCharacteristic {
        val definition = table.find(ref) ?: throw PeripheralFailures.exception(PeripheralFailureCodes.LOCAL_ATTRIBUTE_NOT_FOUND)
        if (central != null && definition.valueScope == ValueScope.Shared) {
            throw PeripheralFailures.exception(PeripheralFailureCodes.INVALID_VALUE_SCOPE)
        }
        if (value.size > LocalCharacteristic.MAX_ATTRIBUTE_BYTES) {
            throw PeripheralFailures.exception(FailureCode.PAYLOAD_TOO_LARGE, message = "${value.size} bytes > 512")
        }
        return definition
    }
}
