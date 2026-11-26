package kr.co.nucode.ble.peripheral

import java.io.Closeable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.BleUuid

/**
 * 폰의 광고와 GATT 서버. 한 프로세스에 하나만 만든다(둘이면 같은 GATT 데이터베이스에 서비스가 섞인다).
 *
 * 명령은 모듈 전용 단일 스레드에서 차례로 돈다. 실패는 [kr.co.nucode.ble.BleException] 으로 던진다.
 * 앱이 포그라운드 서비스 없이 화면을 끄면 약 5분 뒤 프로세스가 멈춰 요청에 답하지 못한다.
 */
public interface BlePeripheral : Closeable {
    /** peripheral 권한(31+ BLUETOOTH_ADVERTISE · BLUETOOTH_CONNECT) 기준 어댑터 상태. central 값과 다를 수 있다. */
    public val adapterState: StateFlow<AdapterState>

    public val advertisingState: StateFlow<AdvertisingState>

    /**
     * 광고를 시작하고 OS 가 시작을 알리면 돌아온다. 같은 요청으로 이미 광고 중이면 아무 일 없이 성공한다.
     * 블루투스가 꺼지면 광고는 `Idle(ADVERTISING_STOPPED_BY_ADAPTER)` 가 되고 다시 시작하지 않는다.
     */
    public suspend fun startAdvertising(request: AdvertiseRequest)

    /** 멱등. 상태가 `Idle(null)` 이 된다. 실패하지 않는다. close 뒤에도 아무 일 없이 돌아온다. */
    public suspend fun stopAdvertising()

    /** 앱이 등록한 서비스(등록 의도). 블루투스가 꺼져도 남고, 다시 켜지면 모듈이 다시 올린다. */
    public val services: StateFlow<List<LocalService>>

    /** 이 폰과 BLE 로 연결된 기기. 서버가 열린 뒤(첫 [addService])부터 채운다. [KnownCentral] 참고. */
    public val centrals: StateFlow<List<KnownCentral>>

    /** 받은 요청, 구독, 오류 응답, 재등록 실패의 기록. 버퍼가 차면 새 사건을 버린다. */
    public val events: Flow<PeripheralEvent>

    /**
     * OS 등록이 끝나면 돌아온다. 여러 번 불러도 하나씩 차례로 등록한다. 첫 호출 때 GATT 서버를 연다.
     * 실패: `DUPLICATE_LOCAL_ATTRIBUTE`, `UNSUPPORTED_DESCRIPTOR`, `SERVICE_ADD_FAILED`, `OPERATION_TIMEOUT`.
     */
    public suspend fun addService(service: LocalService)

    /** 멱등. 그 서비스의 사본과 구독도 지운다. 실패하지 않는다. close 뒤에도 아무 일 없이 돌아온다. */
    public suspend fun removeService(uuid: BleUuid)

    /** 멱등. 서버는 열어 둔다. 실패하지 않는다. close 뒤에도 아무 일 없이 돌아온다. */
    public suspend fun removeAllServices()

    /**
     * 값만 바꾸고 알림은 보내지 않는다. [central] 이 null 이면 기본값과 모든 사본, 지정하면 그 central 의 사본만 바꾼다.
     * 실패: `LOCAL_ATTRIBUTE_NOT_FOUND`, `PAYLOAD_TOO_LARGE`(512 초과), `INVALID_VALUE_SCOPE`(Shared 에 central 지정),
     * `CENTRAL_NOT_CONNECTED`.
     */
    public suspend fun setValue(characteristic: LocalCharacteristicRef, value: ByteArray, central: CentralId? = null)

    /**
     * [setValue] 와 같은 대상의 값을 바꾼 뒤 대상 중 구독한 central 에 하나씩 보낸다.
     * 값이 대상 중 한 central 의 [KnownCentral.maxNotifyLength] 라도 넘으면 아무에게도 보내지 않고 값도 바꾸지 않고
     * `PAYLOAD_TOO_LARGE` 를 던진다. 지정한 central 이 없으면 `CENTRAL_NOT_CONNECTED`, 구독하지 않았으면 `NOT_SUBSCRIBED`.
     * 일부만 실패하면 던지지 않고 [NotifyResult.failed] 에 싣는다. 호출자가 취소돼도 대기열에 들어간 알림은 끝까지 간다.
     */
    public suspend fun notify(characteristic: LocalCharacteristicRef, value: ByteArray, central: CentralId? = null): NotifyResult

    /** 멱등. 광고를 멈추고 서버를 닫는다. 정리는 모듈 스레드에서 곧 끝나고, 뒤의 명령은 `PERIPHERAL_CLOSED` 다(정리 명령 [stopAdvertising], [removeService], [removeAllServices] 는 무동작). */
    override fun close()
}
