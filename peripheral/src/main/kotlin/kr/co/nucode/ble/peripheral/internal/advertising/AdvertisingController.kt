package kr.co.nucode.ble.peripheral.internal.advertising

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.peripheral.AdvertiseRequest
import kr.co.nucode.ble.peripheral.AdvertisingState
import kr.co.nucode.ble.peripheral.PeripheralFailureCodes
import kr.co.nucode.ble.peripheral.internal.PeripheralFailures
import kr.co.nucode.ble.peripheral.internal.port.AdvertiseResult
import kr.co.nucode.ble.peripheral.internal.port.AdvertiserPort
import kr.co.nucode.ble.peripheral.internal.port.StartCall

/**
 * 광고 상태와 플랫폼 광고 하나의 소유자. 모듈 스레드에서만 불린다.
 * 시작 명령은 [startLock] 으로 한 번에 하나만 돈다. 뒤의 명령은 앞의 결과(광고 중인 요청)를 보고 판정한다.
 */
internal class AdvertisingController(
    private val port: AdvertiserPort,
    private val timeoutMillis: Long,
    private val post: (() -> Unit) -> Unit,
    private val ensureReady: () -> Unit,
) {
    private val _state = MutableStateFlow<AdvertisingState>(AdvertisingState.Idle(null))
    val state: StateFlow<AdvertisingState> = _state.asStateFlow()

    private val startLock = Mutex()
    private var closed: BleFailure? = null
    private var pending: CompletableDeferred<Outcome>? = null

    /** 시작 대기의 끝. 플랫폼 결과이거나, 기다리는 동안 stop · 어댑터 상실 · close 가 끊은 것이다. */
    private sealed interface Outcome {
        data class Platform(val result: AdvertiseResult) : Outcome
        data class Aborted(val failure: BleFailure) : Outcome
    }

    suspend fun start(request: AdvertiseRequest) = startLock.withLock {
        closed?.let { throw BleException(it) }
        when (val current = _state.value) {
            is AdvertisingState.Advertising ->
                if (current.request == request) return@withLock else throw PeripheralFailures.exception(PeripheralFailureCodes.ADVERTISING_ALREADY_RUNNING)
            is AdvertisingState.Idle -> Unit
        }
        if (!AdvertisingPayload.fits(request)) {
            throw PeripheralFailures.exception(
                PeripheralFailureCodes.ADVERTISING_DATA_TOO_LARGE,
                message = "advertise data ${AdvertisingPayload.advertiseDataBytes(request)} bytes > ${AdvertisingPayload.LEGACY_MAX_BYTES}",
            )
        }
        ensureReady()
        val result = CompletableDeferred<Outcome>()
        pending = result
        val call = port.start(request) { outcome -> post { result.complete(Outcome.Platform(outcome)) } }
        if (call != StartCall.Accepted) {
            pending = null
            throw BleException(startCallFailure(call))
        }
        val outcome = try {
            withTimeoutOrNull(timeoutMillis) { result.await() }
        } catch (e: CancellationException) {
            // 호출자가 떠나도 OS 는 받아들인 광고를 시작한다. 상태와 어긋나지 않게 멈춘다.
            if (pending === result) pending = null
            port.stop()
            throw e
        }
        if (pending === result) pending = null
        when (outcome) {
            Outcome.Platform(AdvertiseResult.Started) -> _state.value = AdvertisingState.Advertising(request)
            is Outcome.Platform -> fail(startFailure((outcome.result as AdvertiseResult.Failed).errorCode))
            // 끊은 쪽(stop · 어댑터 상실 · close)이 상태를 이미 정했다.
            is Outcome.Aborted -> {
                port.stop()
                throw BleException(outcome.failure)
            }
            null -> {
                port.stop()
                fail(PeripheralFailures.of(FailureCode.OPERATION_TIMEOUT, message = "advertising start callback timed out"))
            }
        }
    }

    fun stop() {
        abort(PeripheralFailures.of(PeripheralFailureCodes.ADVERTISING_START_FAILED, message = "stopped while starting"))
        port.stop()
        _state.value = AdvertisingState.Idle(null)
    }

    /** 블루투스가 꺼지거나 권한을 잃었다. 광고 중이면 실패 상태로 끝내고 다시 시작하지 않는다. */
    fun onAdapterLost() {
        val starting = pending != null
        if (!starting && _state.value !is AdvertisingState.Advertising) return
        val failure = PeripheralFailures.of(PeripheralFailureCodes.ADVERTISING_STOPPED_BY_ADAPTER)
        abort(failure)
        port.stop()
        _state.value = AdvertisingState.Idle(failure)
    }

    /** close 때 부른다. 기다리던 시작은 [failure] 로 끝나고 광고는 멈춘다. */
    fun close(failure: BleFailure) {
        closed = failure
        abort(failure)
        port.stop()
        _state.value = AdvertisingState.Idle(null)
    }

    private fun abort(failure: BleFailure) {
        pending?.complete(Outcome.Aborted(failure))
        pending = null
    }

    private fun fail(failure: BleFailure): Nothing {
        _state.value = AdvertisingState.Idle(failure)
        throw BleException(failure)
    }

    private fun startCallFailure(call: StartCall): BleFailure = when (call) {
        StartCall.AdapterUnavailable -> PeripheralFailures.of(FailureCode.ADAPTER_UNAVAILABLE)
        StartCall.Unsupported -> PeripheralFailures.of(PeripheralFailureCodes.ADVERTISING_UNSUPPORTED)
        StartCall.PermissionDenied -> PeripheralFailures.of(
            FailureCode.PERMISSION_DENIED,
            platformDetail = PeripheralFailures.android("android.security", apiOperation = API_START),
        )
        StartCall.Accepted -> error("accepted is not a failure")
    }

    private fun startFailure(errorCode: Int): BleFailure {
        val code = when (errorCode) {
            DATA_TOO_LARGE -> PeripheralFailureCodes.ADVERTISING_DATA_TOO_LARGE
            TOO_MANY_ADVERTISERS -> PeripheralFailureCodes.ADVERTISING_TOO_MANY_ADVERTISERS
            ALREADY_STARTED -> PeripheralFailureCodes.ADVERTISING_ALREADY_RUNNING
            FEATURE_UNSUPPORTED -> PeripheralFailureCodes.ADVERTISING_UNSUPPORTED
            else -> PeripheralFailureCodes.ADVERTISING_START_FAILED
        }
        return PeripheralFailures.of(
            code,
            platformDetail = PeripheralFailures.android(
                "android.bluetooth.le.advertise",
                statusCode = errorCode,
                apiOperation = "onStartFailure",
                symbolicName = SYMBOLS[errorCode],
            ),
        )
    }

    companion object {
        const val API_START = "startAdvertising"

        // android.bluetooth.le.AdvertiseCallback.ADVERTISE_FAILED_* (JVM 시험에서 android 상수를 읽지 않으려고 값을 둔다)
        const val DATA_TOO_LARGE = 1
        const val TOO_MANY_ADVERTISERS = 2
        const val ALREADY_STARTED = 3
        const val INTERNAL_ERROR = 4
        const val FEATURE_UNSUPPORTED = 5

        private val SYMBOLS = mapOf(
            DATA_TOO_LARGE to "ADVERTISE_FAILED_DATA_TOO_LARGE",
            TOO_MANY_ADVERTISERS to "ADVERTISE_FAILED_TOO_MANY_ADVERTISERS",
            ALREADY_STARTED to "ADVERTISE_FAILED_ALREADY_STARTED",
            INTERNAL_ERROR to "ADVERTISE_FAILED_INTERNAL_ERROR",
            FEATURE_UNSUPPORTED to "ADVERTISE_FAILED_FEATURE_UNSUPPORTED",
        )
    }
}
