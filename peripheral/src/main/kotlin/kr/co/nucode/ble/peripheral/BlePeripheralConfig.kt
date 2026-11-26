package kr.co.nucode.ble.peripheral

/**
 * peripheral 배선 설정.
 *
 * @param operationTimeoutMillis OS 완료 콜백(광고 시작, 서비스 등록, 알림 보냄)을 기다리는 상한.
 * @param eventBufferCapacity [BlePeripheral.events] 버퍼. 차면 새 사건을 버린다(core `events` 와 같은 규칙).
 */
public class BlePeripheralConfig(
    public val operationTimeoutMillis: Long = 5_000,
    public val eventBufferCapacity: Int = 64,
) {
    init {
        require(operationTimeoutMillis > 0) { "operationTimeoutMillis must be positive" }
        require(eventBufferCapacity > 0) { "eventBufferCapacity must be positive" }
    }

    override fun equals(other: Any?): Boolean =
        other is BlePeripheralConfig &&
            operationTimeoutMillis == other.operationTimeoutMillis &&
            eventBufferCapacity == other.eventBufferCapacity

    override fun hashCode(): Int = 31 * operationTimeoutMillis.hashCode() + eventBufferCapacity

    override fun toString(): String =
        "BlePeripheralConfig(operationTimeoutMillis=$operationTimeoutMillis, eventBufferCapacity=$eventBufferCapacity)"
}
