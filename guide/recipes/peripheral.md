# 레시피: 폰을 peripheral 로 쓰기

> 이 레시피는 `:peripheral` 모듈입니다. 폰이 광고를 내고 GATT 서버를 열어, 다른 기기(central)가 폰에 붙게 합니다.
> 모듈 추가와 권한은 [설치](../install.md#24-peripheral-모듈)에 있습니다. 예시 코드는
> [`GuidePeripheralSnippets.kt`](../../sample/src/main/kotlin/kr/co/nucode/ble/sample/GuidePeripheralSnippets.kt)의 같은 이름 블록과 글자 그대로 같고,
> `./gradlew :sample:assembleDebug` 로 컴파일이 확인됩니다.

진입점은 `BlePeripheral` 이고 `AndroidBlePeripheralFactory.create(context)` 로 만듭니다. 만들기는 실패하지 않고, 권한과 블루투스 상태는 명령 때 봅니다.
한 프로세스에 하나만 만드세요. 둘이면 같은 GATT 데이터베이스에 서비스가 섞입니다.
central 모듈(`BleClient`)과 함께 써도 됩니다.

| 공개 API | 하는 일 |
|---|---|
| `adapterState` | peripheral 권한 기준 어댑터 상태. central 쪽 `BleClient.adapterState` 와 다를 수 있습니다 |
| `startAdvertising(request)` · `stopAdvertising()` · `advertisingState` | 광고 시작 · 중지 · 상태 |
| `addService(service)` · `removeService(uuid)` · `removeAllServices()` · `services` | 서비스 등록 · 삭제 · 등록한 목록 |
| `centrals` | 연결된 central, 구독, 알림 한 번의 최대 길이(`maxNotifyLength`) |
| `events` | 받은 요청과 서버 사건 기록 |
| `setValue(ref, value, central)` · `notify(ref, value, central)` | 값 바꾸기 · 값 바꾸고 구독자에게 보내기 |
| `close()` | 광고를 멈추고 서버를 닫습니다 |

## 5.17 권한 요청

**언제 쓰나.** 광고나 서비스 등록 전에. 기기 API 31 이상이고 앱 targetSdk 31 이상이면 런타임 권한이 둘 필요합니다.

```kotlin
/** peripheral 이 런타임에 요청할 권한(앱 targetSdk 31 이상 기준). Android 11 이하는 요청할 것이 없습니다. */
fun peripheralPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        emptyArray()
    }
```

**주의점**

- 광고에는 `BLUETOOTH_ADVERTISE`, GATT 서버에는 `BLUETOOTH_CONNECT` 가 필요합니다. 광고만 하는 앱은 `BLUETOOTH_ADVERTISE` 만 받아도 광고가 됩니다.
- 권한이 없으면 명령이 `PERMISSION_DENIED` 로 실패합니다. central 과 달리 위치 권한은 필요 없습니다.

## 5.18 서비스 등록과 광고 시작

**언제 쓰나.** 폰을 central 이 찾아 붙을 수 있는 기기로 만들 때.

```kotlin
// 예시 UUID 입니다. 앱의 UUID 로 바꿔 쓰세요.
val ECHO_SERVICE = BleUuid(UUID.fromString("7a1e0001-3c4d-4e5f-8a9b-0c1d2e3f4a5b"))
val ECHO_TX = BleUuid(UUID.fromString("7a1e0002-3c4d-4e5f-8a9b-0c1d2e3f4a5b")) // 폰 → central (Read, Notify)
val ECHO_RX = BleUuid(UUID.fromString("7a1e0003-3c4d-4e5f-8a9b-0c1d2e3f4a5b")) // central → 폰 (Write)
val ECHO_TX_REF = LocalCharacteristicRef(ECHO_SERVICE, ECHO_TX)
```

```kotlin
/** 서비스를 등록하고 광고를 시작합니다. 실패는 BleException 으로 올라옵니다. */
suspend fun startEchoServer(context: Context): BlePeripheral {
    val peripheral = AndroidBlePeripheralFactory.create(context)
    try {
        peripheral.addService(
            LocalService(
                ECHO_SERVICE,
                listOf(
                    LocalCharacteristic(
                        uuid = ECHO_TX,
                        properties = setOf(CharacteristicProperty.Read, CharacteristicProperty.Notify),
                        value = "hello".encodeToByteArray(),
                    ),
                    LocalCharacteristic(
                        uuid = ECHO_RX,
                        properties = setOf(CharacteristicProperty.WriteWithResponse, CharacteristicProperty.WriteWithoutResponse),
                    ),
                ),
            ),
        )
        peripheral.startAdvertising(
            AdvertiseRequest(
                serviceUuids = listOf(ECHO_SERVICE),
                includeDeviceName = true, // 이름은 scan response 에 실립니다
            ),
        )
    } catch (e: BleException) {
        peripheral.close()
        throw e
    }
    return peripheral
}
```

**주의점**

- `addService` 는 OS 등록이 끝나면 돌아옵니다. 여러 번 불러도 하나씩 차례로 등록합니다. 첫 호출 때 GATT 서버를 엽니다.
- 권한은 `properties` 와 `readSecurity` · `writeSecurity` 에서 정해집니다. `Read` 가 있으면 읽기, Write 둘 중 하나가 있으면 쓰기를 받습니다.
  보안 기본값은 `AttributeSecurity.Open`(암호화 없음)입니다. `Encrypted` 면 암호화된 링크에서만 받고, 페어링하지 않은 central 에는 OS 가 페어링을 요청합니다.
  이 거절은 OS 가 앱 콜백 전에 답하므로 `events` 에 남지 않습니다.
  `subscribeSecurity` 는 구독(모듈이 붙이는 CCCD)에 적용하고, Notify · Indicate 가 없으면 무시합니다.
  읽기만 잠그면 페어링하지 않은 central 도 구독해 알림으로 값을 받습니다. 민감한 값이면 세 값을 모두 `Encrypted` 로 둡니다.
  `Notify` · `Indicate` 가 있으면 모듈이 구독용 CCCD(0x2902)를 붙입니다. 앱은 CCCD 를 넣지 않습니다.
- descriptor 는 사용자 설명(0x2901)과 형식(0x2904)만 등록됩니다(`LocalDescriptor.userDescription`, `LocalDescriptor.presentationFormat`). 다른 UUID 는 `UNSUPPORTED_DESCRIPTOR` 입니다.
- 같은 요청으로 이미 광고 중이면 `startAdvertising` 은 아무 일 없이 성공합니다. 다른 요청이면 `ADVERTISING_ALREADY_RUNNING` 입니다. 바꾸려면 `stopAdvertising()` 뒤 다시 시작합니다.
- 광고 크기는 시작 전에 모듈이 계산합니다. 넘으면 `ADVERTISING_DATA_TOO_LARGE` 이고 잘라 내지 않습니다([한계](#한계)).

## 5.19 받은 요청 보기

**언제 쓰나.** central 이 쓴 값을 받아 처리하거나, 읽기 · 구독을 기록할 때.

모듈이 요청에 자동으로 답합니다. 읽기는 저장된 값(또는 `onRead` 가 돌려준 값)으로, 쓰기는 값을 저장하고 성공으로, 구독은 CCCD 쓰기로 처리합니다.
`events` 는 그 기록입니다. 앱이 응답을 고르지는 않습니다.

```kotlin
/** 받은 요청을 기록하고, RX 에 쓴 값을 TX 로 되돌려 보냅니다. */
fun CoroutineScope.echoWrites(peripheral: BlePeripheral): Job = launch {
    peripheral.events.collect { event ->
        when (event) {
            is PeripheralEvent.Write -> if (event.characteristic.characteristicUuid == ECHO_RX) {
                sendToSubscribers(peripheral, event.value)
            }
            is PeripheralEvent.Subscribed -> Log.i("ble", "${event.central.value} 구독")
            is PeripheralEvent.ErrorResponded -> Log.w("ble", "오류 응답 status=${event.status}")
            is PeripheralEvent.ServiceRestoreFailed -> Log.w("ble", "재등록 실패 ${event.failure.code.value}")
            else -> Unit
        }
    }
}
```

**주의점**

- `events` 는 기록용입니다. 버퍼(`BlePeripheralConfig.eventBufferCapacity`, 기본 64)가 차면 새 사건을 버립니다. 현재 상태는 `centrals` 와 `services` 로 봅니다.
- `Read` 사건은 offset 0 읽기마다 하나입니다. 긴 쓰기(prepared write)는 실행 때 characteristic 마다 `Write` 하나입니다.
- 프로토콜상 맞지 않는 요청(속성에 없는 동작, 범위 밖 offset, 512바이트 초과, 고정 descriptor 쓰기, `onRead` 예외)에는 모듈이 오류로 답하고 `ErrorResponded` 를 냅니다. `status` 는 Android GATT status 입니다.
- `onRead` 는 모듈 스레드에서 동기로 불립니다. 빨리 돌아와야 합니다.

## 5.20 값 바꾸기와 notify

**언제 쓰나.** 구독한 central 에 새 값을 보낼 때. 값만 바꾸고 보내지 않으려면 `setValue` 를 씁니다.

```kotlin
/** 값을 바꾸고 구독한 central 모두에게 보냅니다. */
suspend fun sendToSubscribers(peripheral: BlePeripheral, value: ByteArray) {
    try {
        val result = peripheral.notify(ECHO_TX_REF, value)
        result.failed.forEach { (central, failure) -> Log.w("ble", "${central.value} 보내기 실패 ${failure.code.value}") }
    } catch (e: BleException) {
        if (e.failure.code == FailureCode.PAYLOAD_TOO_LARGE) {
            // 대상 중 한 central 의 maxNotifyLength 라도 넘었습니다. 아무에게도 보내지 않았고 값도 그대로입니다.
            Log.w("ble", "너무 김: ${value.size}B, 한도 ${peripheral.centrals.value.minOfOrNull { it.maxNotifyLength }}")
        } else {
            throw e
        }
    }
}
```

**주의점**

- `notify` 는 길이를 먼저 봅니다. 값이 대상 중 한 central 의 `maxNotifyLength` 라도 넘으면 아무에게도 보내지 않고 값도 바꾸지 않고 `PAYLOAD_TOO_LARGE` 를 던집니다.
  모듈은 긴 값을 나눠 보내지 않습니다. `maxNotifyLength` 는 MTU − 3 이고, MTU 를 받기 전에는 20 입니다.
- 일부 central 에만 실패하면 던지지 않고 `NotifyResult.failed` 에 싣습니다. `sentTo` 는 OS 가 보낼 대기열에 받아들였다는 뜻이고, 상대가 받았다는 뜻은 아닙니다.
- `central` 을 지정하면 그 central 에만 보냅니다. 없으면 `CENTRAL_NOT_CONNECTED`, 구독하지 않았으면 `NOT_SUBSCRIBED` 입니다.
- central 마다 다른 값을 두려면 `LocalCharacteristic(valueScope = ValueScope.PerCentral)` 로 등록하고 `central` 을 지정해 바꿉니다. `Shared` 에 `central` 을 지정하면 `INVALID_VALUE_SCOPE` 입니다.
- 호출자가 취소돼도 대기열에 들어간 알림은 끝까지 갑니다.

## 5.21 닫기

```kotlin
/** 광고를 멈추고 서버를 닫습니다. 닫은 객체는 다시 쓰지 못하므로 다시 열 때는 새로 만듭니다. */
fun stopEchoServer(peripheral: BlePeripheral, receiver: Job) {
    receiver.cancel()
    peripheral.close()
}
```

- `close()` 는 멱등입니다. 광고를 멈추고 서버를 닫고 `services` 를 비웁니다. 닫은 뒤의 명령은 `PERIPHERAL_CLOSED` 입니다.
- 정리 명령 `stopAdvertising` · `removeService` · `removeAllServices` 는 닫은 뒤에도 실패 없이 아무 일도 하지 않습니다.

## 한계

- **백그라운드.** 포그라운드 서비스 없이 화면이 꺼지면 약 5분 뒤 앱 프로세스가 멈춥니다. 광고와 연결은 OS 가 이어 가지만 모듈이 읽기 요청에 답하지 못해 central 쪽에서 시간 초과가 납니다
  (실기기에서 30초 · 2분은 성공, 5분 · 10분은 읽기 시간 초과). 백그라운드에서 서버를 살려 두려면 앱이 포그라운드 서비스를 띄웁니다. 모듈은 포그라운드 서비스를 만들지 않습니다.
- **값 길이 512바이트.** characteristic 값은 512바이트(`LocalCharacteristic.MAX_ATTRIBUTE_BYTES`)를 넘지 못합니다. `setValue` · `notify` 는 `PAYLOAD_TOO_LARGE`, 처음 값은 생성자에서 `IllegalArgumentException` 입니다.
  central 이 513바이트를 쓰면 Android 가 앱에 전달하기 전에 512바이트로 잘라 단일 쓰기로 줍니다(실기기 관측). 모듈은 이 잘림을 알 수 없습니다. 600바이트 긴 쓰기에는 모듈이 길이 오류(ATT 0x0D)로 답합니다.
- **광고 크기.** legacy 광고 31바이트입니다. 연결 가능 광고는 flags 3바이트가 들어가 28바이트가 남습니다. 필드마다 헤더 2바이트, manufacturer data 는 회사 ID 2바이트가 더 듭니다.
- **기기 이름은 scan response.** `includeDeviceName = true` 의 이름(폰 블루투스 이름)은 광고 본문이 아니라 scan response 에 실립니다. 광고 본문을 앱 데이터에 남기기 위해서입니다.
  이름이 scan response 31바이트를 넘으면 OS 가 실패를 알리고 `ADVERTISING_DATA_TOO_LARGE` 가 됩니다. central 은 scan response 를 받은 뒤에 이름을 봅니다.
- **블루투스 꺼짐 · 다시 켜짐.** 꺼지면 광고는 `AdvertisingState.Idle(ADVERTISING_STOPPED_BY_ADAPTER)` 가 되고, 다시 켜져도 광고는 다시 시작하지 않습니다. 앱이 `startAdvertising` 을 다시 부릅니다.
  서비스는 모듈이 다시 올립니다. 다시 올리지 못한 서비스는 `ServiceRestoreFailed` 사건을 내고 `services` 에서 빠집니다.
- **central 목록.** Android 는 이 폰과 BLE 로 연결된 모든 기기를 `centrals` 에 넣습니다. 이 폰이 central 로 연결한 기기도 들어갑니다. 서버가 열린 뒤(첫 `addService`)의 연결부터 채웁니다.
- **검증 범위.** Pixel 5a(Android 14) 서버 + iPhone central 한 조합에서 광고, 512바이트 읽기, 길이 초과 쓰기, 연속 알림, 구독, 끊김 중 알림을 확인했습니다.
  `Encrypted` 는 페어링하지 않은 central 의 접근이 막히는 것까지 실기기로 확인했습니다. 페어링을 승인한 뒤의 성공은 확인하지 않았습니다. 여러 central 동시 접속과 실제 블루투스 토글 뒤 재등록은 실기기로 확인하지 않았습니다(재등록은 단위 시험으로만 확인).
