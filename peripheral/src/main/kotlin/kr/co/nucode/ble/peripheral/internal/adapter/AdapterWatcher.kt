package kr.co.nucode.ble.peripheral.internal.adapter

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.peripheral.internal.PeripheralFailures
import kr.co.nucode.ble.peripheral.internal.port.AdapterPort
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole

/**
 * peripheral 어댑터 상태의 소유자. 모듈 스레드에서만 불린다.
 *
 * 게시 값([state])은 두 권한을 함께 본다. 쓸 수 있는지의 판정은 권한마다 따로 한다: 광고만 하는 앱(CONNECT 없음)도
 * 블루투스 꺼짐을 알아야 하기 때문이다. 권한마다 Ready 에서 떨어질 때 [onLost], 돌아올 때 [onReturned] 를 전이당 한 번 부른다.
 * 리시버가 놓친 변화(설정 앱의 권한 변경)도 다음 명령의 [ensureReady] 재계산에서 잡는다.
 */
internal class AdapterWatcher(
    private val port: AdapterPort,
    private val onLost: (PeripheralRole, AdapterState) -> Unit,
    private val onReturned: (PeripheralRole) -> Unit,
) {
    private val _state = MutableStateFlow(port.observe(ALL_ROLES))
    val state: StateFlow<AdapterState> = _state.asStateFlow()

    private val roleStates: MutableMap<PeripheralRole, AdapterState> =
        PeripheralRole.entries.associateWithTo(mutableMapOf()) { port.observe(setOf(it)) }

    fun refresh() {
        _state.value = port.observe(ALL_ROLES)
        PeripheralRole.entries.forEach { role ->
            val previous = roleStates.getValue(role)
            val current = port.observe(setOf(role))
            roleStates[role] = current
            val wasReady = previous is AdapterState.Ready
            val isReady = current is AdapterState.Ready
            if (wasReady && !isReady) onLost(role, current)
            if (!wasReady && isReady) onReturned(role)
        }
    }

    /** [role] 권한 기준으로 Ready 가 아니면 던진다. Android 는 Unknown 을 내지 않아 기다리지 않는다. */
    fun ensureReady(role: PeripheralRole, apiOperation: String) {
        refresh()
        val value = roleStates.getValue(role)
        if (value !is AdapterState.Ready) throw BleException(PeripheralFailures.fromAdapter(value, apiOperation))
    }

    private companion object {
        val ALL_ROLES = PeripheralRole.entries.toSet()
    }
}
