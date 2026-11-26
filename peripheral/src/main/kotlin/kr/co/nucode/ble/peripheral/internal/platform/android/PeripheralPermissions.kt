package kr.co.nucode.ble.peripheral.internal.platform.android

import android.Manifest
import android.os.Build
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole

/**
 * peripheral 권한 판정. core 의 central 표(SCAN · CONNECT · 위치)와 다르다.
 * - SDK 31+ 이고 targetSdk 31+: 광고는 BLUETOOTH_ADVERTISE, GATT 서버는 BLUETOOTH_CONNECT. 선언이 없으면 요청 불가.
 * - 그 밖: 설치 때 부여되는 BLUETOOTH · BLUETOOTH_ADMIN 선언만 본다. 광고와 서버에는 위치 권한이 필요 없다.
 * sdkInt 와 targetSdkInt 를 인자로 받아 JVM 시험에서 버전 표를 돌린다.
 */
internal object PeripheralPermissions {
    fun evaluate(
        sdkInt: Int,
        targetSdkInt: Int,
        roles: Set<PeripheralRole>,
        declared: Set<String>,
        isGranted: (String) -> Boolean,
    ): AdapterState.Unauthorized? {
        val runtime = sdkInt >= Build.VERSION_CODES.S && targetSdkInt >= Build.VERSION_CODES.S
        if (!runtime) {
            val legacy = listOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
            return if (legacy.all { it in declared }) null else AdapterState.Unauthorized(canRequest = false)
        }
        val required = roles.map { role ->
            when (role) {
                PeripheralRole.Advertise -> Manifest.permission.BLUETOOTH_ADVERTISE
                PeripheralRole.Server -> Manifest.permission.BLUETOOTH_CONNECT
            }
        }
        return when {
            required.any { it !in declared } -> AdapterState.Unauthorized(canRequest = false)
            required.all(isGranted) -> null
            else -> AdapterState.Unauthorized(canRequest = true)
        }
    }
}
