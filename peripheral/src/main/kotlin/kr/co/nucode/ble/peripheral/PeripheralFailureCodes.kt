package kr.co.nucode.ble.peripheral

import kr.co.nucode.ble.FailureCode

/**
 * peripheral 모듈만 내는 실패 코드. 목록은 `contract/peripheral-failure-codes.json` 과 같다.
 * 같은 뜻의 core 코드(ADAPTER_UNAVAILABLE, BLE_UNSUPPORTED, PERMISSION_DENIED, PAYLOAD_TOO_LARGE,
 * OPERATION_TIMEOUT)는 [FailureCode] 의 상수를 그대로 쓴다.
 */
public object PeripheralFailureCodes {
    /** Android 전용. */
    public val ADVERTISING_UNSUPPORTED: FailureCode = FailureCode("ADVERTISING_UNSUPPORTED")
    public val ADVERTISING_ALREADY_RUNNING: FailureCode = FailureCode("ADVERTISING_ALREADY_RUNNING")
    public val ADVERTISING_DATA_TOO_LARGE: FailureCode = FailureCode("ADVERTISING_DATA_TOO_LARGE")
    /** Android 전용. */
    public val ADVERTISING_TOO_MANY_ADVERTISERS: FailureCode = FailureCode("ADVERTISING_TOO_MANY_ADVERTISERS")
    public val ADVERTISING_START_FAILED: FailureCode = FailureCode("ADVERTISING_START_FAILED")
    public val ADVERTISING_STOPPED_BY_ADAPTER: FailureCode = FailureCode("ADVERTISING_STOPPED_BY_ADAPTER")
    public val SERVICE_ADD_FAILED: FailureCode = FailureCode("SERVICE_ADD_FAILED")
    public val DUPLICATE_LOCAL_ATTRIBUTE: FailureCode = FailureCode("DUPLICATE_LOCAL_ATTRIBUTE")
    public val UNSUPPORTED_DESCRIPTOR: FailureCode = FailureCode("UNSUPPORTED_DESCRIPTOR")
    public val LOCAL_ATTRIBUTE_NOT_FOUND: FailureCode = FailureCode("LOCAL_ATTRIBUTE_NOT_FOUND")
    public val INVALID_VALUE_SCOPE: FailureCode = FailureCode("INVALID_VALUE_SCOPE")
    public val CENTRAL_NOT_CONNECTED: FailureCode = FailureCode("CENTRAL_NOT_CONNECTED")
    public val NOT_SUBSCRIBED: FailureCode = FailureCode("NOT_SUBSCRIBED")
    /** Android 전용. */
    public val NOTIFY_FAILED: FailureCode = FailureCode("NOTIFY_FAILED")
    public val PERIPHERAL_CLOSED: FailureCode = FailureCode("PERIPHERAL_CLOSED")
}
