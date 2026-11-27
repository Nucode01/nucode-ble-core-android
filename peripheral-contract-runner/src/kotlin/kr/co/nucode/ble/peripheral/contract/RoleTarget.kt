package kr.co.nucode.ble.peripheral.contract

import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.peripheral.BlePeripheral
import kr.co.nucode.ble.peripheral.LocalCharacteristicRef

/** 시나리오 하나의 시험 대상. sim 은 가짜 플랫폼, device 는 실제 폰과 반대편 폰의 ble-core central 이다. */
internal interface RoleTarget {
    val platform: String

    /** 시험 대상 폰의 peripheral. 러너가 첫 단계 전에 이미 만든 것이다. */
    val peripheral: BlePeripheral

    val central: RoleCentral
}

/**
 * 상대 central(README §단계 · 상대 central 동작). 실패는 [RoleCentralFailure] 로 던진다.
 * 받은 알림은 [onNotification] 으로 알린다. 러너가 첫 단계 전에 정한다.
 */
internal interface RoleCentral {
    var onNotification: ((LocalCharacteristicRef) -> Unit)?

    /** 서비스 UUID 로 찾으면 true, [timeoutMs] 안에 못 찾으면 false. 어느 쪽이든 스캔을 멈추고 돌아온다. */
    suspend fun scan(service: BleUuid, timeoutMs: Long): Boolean

    /** 가장 최근에 찾은 기기에 연결하고 Ready 까지 기다린다. */
    suspend fun connect()

    /** 멱등. 연결이 없으면 아무 일도 하지 않는다. */
    suspend fun disconnect()

    /** 러너의 정리 단계. 연결을 끊고 구독을 비운다. device 는 단계(`perform`)와 다른 메시지(`finish`)로 보낸다. */
    suspend fun finish() = disconnect()

    suspend fun read(ref: LocalCharacteristicRef): ByteArray

    suspend fun write(ref: LocalCharacteristicRef, value: ByteArray, withResponse: Boolean)

    suspend fun subscribe(ref: LocalCharacteristicRef)

    suspend fun unsubscribe(ref: LocalCharacteristicRef)
}

/** 상대 central 의 실패. [code] 는 ble-core 의 core 실패 코드다. */
internal class RoleCentralFailure(val code: String, message: String? = null) : Exception(message ?: code)
