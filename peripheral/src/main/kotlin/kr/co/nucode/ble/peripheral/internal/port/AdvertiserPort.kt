package kr.co.nucode.ble.peripheral.internal.port

import kr.co.nucode.ble.peripheral.AdvertiseRequest

internal interface AdvertiserPort {
    /** 광고 시작 요청. 동기 결과가 [StartCall.Accepted] 일 때만 [onResult] 가 한 번 온다(플랫폼 스레드). */
    fun start(request: AdvertiseRequest, onResult: (AdvertiseResult) -> Unit): StartCall

    /** 멱등. 시작한 광고가 없거나 어댑터가 꺼져 있어도 던지지 않는다. */
    fun stop()
}

internal sealed interface StartCall {
    data object Accepted : StartCall
    data object AdapterUnavailable : StartCall
    data object Unsupported : StartCall
    data object PermissionDenied : StartCall
}

internal sealed interface AdvertiseResult {
    data object Started : AdvertiseResult

    /** Android `AdvertiseCallback.ADVERTISE_FAILED_*` 값. */
    data class Failed(val errorCode: Int) : AdvertiseResult
}
