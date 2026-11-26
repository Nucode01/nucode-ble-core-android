package kr.co.nucode.ble.peripheral.internal.port

import kr.co.nucode.ble.AdapterState

/** 명령이 필요로 하는 권한 묶음. 31+ 에서 광고는 BLUETOOTH_ADVERTISE, GATT 서버는 BLUETOOTH_CONNECT 다. */
internal enum class PeripheralRole { Advertise, Server }

/** 어댑터 사실 조회와 on/off 통지. 어댑터 객체와 리시버는 구현만 안다. */
internal interface AdapterPort {
    /** [roles] 권한 기준의 지금 어댑터 값. 매번 다시 얻는다. 어댑터 없음 → 권한 → on/off 순으로 본다. */
    fun observe(roles: Set<PeripheralRole>): AdapterState

    /** [onChanged] 는 플랫폼 스레드에서 불린다. 받는 쪽이 모듈 스레드로 옮긴다. */
    fun startListening(onChanged: () -> Unit)

    fun stopListening()
}
