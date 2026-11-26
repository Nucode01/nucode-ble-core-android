package kr.co.nucode.ble.peripheral.internal

import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.BleException
import kr.co.nucode.ble.BleFailure
import kr.co.nucode.ble.FailureCategory
import kr.co.nucode.ble.FailureCode
import kr.co.nucode.ble.FailurePhase
import kr.co.nucode.ble.PlatformDetail
import kr.co.nucode.ble.Retryability

/**
 * peripheral 실패 값을 만드는 유일한 곳. core 의 `FailureMapper` 는 internal 이라 쓰지 못하고(peripheral-module.md D2),
 * category · retryability 기본값은 contract 파일과 같은 표를 여기 둔다. `PeripheralFailureCodesTest` 가 대조한다.
 *
 * FailurePhase 는 core 의 닫힌 enum 이라 새 값을 더하지 않는다: 입력 검사 → Validation, 어댑터·권한 → Adapter,
 * 광고·서비스·알림 진행 → Operation, close 뒤 → Close.
 */
internal object PeripheralFailures {
    private class Entry(val category: String, val retryability: Retryability, val phase: FailurePhase)

    val table: Map<String, Pair<String, Retryability>>
        get() = entries.mapValues { it.value.category to it.value.retryability }

    private val entries: Map<String, Entry> = mapOf(
        "ADAPTER_UNAVAILABLE" to Entry("environment", Retryability.AfterEnvironmentChange, FailurePhase.Adapter),
        "BLE_UNSUPPORTED" to Entry("environment", Retryability.Never, FailurePhase.Adapter),
        "PERMISSION_DENIED" to Entry("environment", Retryability.AfterEnvironmentChange, FailurePhase.Adapter),
        "PAYLOAD_TOO_LARGE" to Entry("operation", Retryability.Never, FailurePhase.Validation),
        "OPERATION_TIMEOUT" to Entry("operation", Retryability.NewConnectionMayHelp, FailurePhase.Operation),
        "ADVERTISING_UNSUPPORTED" to Entry("environment", Retryability.Never, FailurePhase.Adapter),
        "ADVERTISING_ALREADY_RUNNING" to Entry("operation", Retryability.Never, FailurePhase.Operation),
        "ADVERTISING_DATA_TOO_LARGE" to Entry("validation", Retryability.Never, FailurePhase.Validation),
        "ADVERTISING_TOO_MANY_ADVERTISERS" to Entry("environment", Retryability.AfterEnvironmentChange, FailurePhase.Operation),
        "ADVERTISING_START_FAILED" to Entry("operation", Retryability.TransientMayHelp, FailurePhase.Operation),
        "ADVERTISING_STOPPED_BY_ADAPTER" to Entry("environment", Retryability.AfterEnvironmentChange, FailurePhase.Adapter),
        "SERVICE_ADD_FAILED" to Entry("operation", Retryability.TransientMayHelp, FailurePhase.Operation),
        "DUPLICATE_LOCAL_ATTRIBUTE" to Entry("validation", Retryability.Never, FailurePhase.Validation),
        "UNSUPPORTED_DESCRIPTOR" to Entry("validation", Retryability.Never, FailurePhase.Validation),
        "LOCAL_ATTRIBUTE_NOT_FOUND" to Entry("validation", Retryability.Never, FailurePhase.Validation),
        "INVALID_VALUE_SCOPE" to Entry("validation", Retryability.Never, FailurePhase.Validation),
        "CENTRAL_NOT_CONNECTED" to Entry("operation", Retryability.Never, FailurePhase.Operation),
        "NOT_SUBSCRIBED" to Entry("operation", Retryability.Never, FailurePhase.Operation),
        "NOTIFY_FAILED" to Entry("operation", Retryability.TransientMayHelp, FailurePhase.Operation),
        "PERIPHERAL_CLOSED" to Entry("operation", Retryability.Never, FailurePhase.Close),
    )

    fun of(
        code: FailureCode,
        retryability: Retryability? = null,
        platformDetail: PlatformDetail? = null,
        message: String? = null,
    ): BleFailure {
        val entry = entries[code.value] ?: error("failure code ${code.value} has no peripheral entry")
        return BleFailure(
            category = FailureCategory(entry.category),
            code = code,
            phase = entry.phase,
            retryability = retryability ?: entry.retryability,
            platformDetail = platformDetail,
            message = message,
        )
    }

    fun exception(code: FailureCode, platformDetail: PlatformDetail? = null, message: String? = null): BleException =
        BleException(of(code, platformDetail = platformDetail, message = message))

    /** Ready 가 아닌 어댑터 값의 명령 거절. 권한 요청이 불가하면(canRequest=false) 다시 시도해도 소용없다. */
    fun fromAdapter(state: AdapterState, apiOperation: String): BleFailure = when (state) {
        AdapterState.Unsupported -> of(FailureCode.BLE_UNSUPPORTED)
        is AdapterState.Unauthorized -> of(
            FailureCode.PERMISSION_DENIED,
            retryability = if (state.canRequest) Retryability.AfterEnvironmentChange else Retryability.Never,
            platformDetail = android("android.security", apiOperation = apiOperation),
        )
        AdapterState.PoweredOff, AdapterState.Resetting, AdapterState.Unknown -> of(FailureCode.ADAPTER_UNAVAILABLE)
        AdapterState.Ready -> throw IllegalArgumentException("Ready adapter state is not a failure")
    }

    fun android(domain: String, statusCode: Int? = null, apiOperation: String, symbolicName: String? = null): PlatformDetail.Android =
        PlatformDetail.Android(domain = domain, statusCode = statusCode, apiOperation = apiOperation, symbolicName = symbolicName)
}
