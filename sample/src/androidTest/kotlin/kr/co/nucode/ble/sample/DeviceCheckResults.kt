package kr.co.nucode.ble.sample

import android.util.Log
import java.util.UUID
import kr.co.nucode.ble.BleUuid
import kr.co.nucode.ble.peripheral.contract.RoleCentralFailure

/**
 * 두 폰 기기 확인(coverage 의 수동 항목)의 결과 줄. logcat 태그 [tag] 에 `RESULT|<단계>|<결과>` 로 남긴다.
 * 판정은 root 가 상대 폰 기록과 함께 한다.
 */
internal class DeviceCheckResults(private val tag: String) {
    fun line(step: String, value: Any?) {
        Log.i(tag, "RESULT|$step|$value")
    }

    /** 단계 하나. 성공이면 결과, core 실패면 `fail <코드>` 를 남기고 null, 상태 오류는 `error <설명>` 을 남기고 null. */
    suspend fun step(name: String, block: suspend () -> String): String? = try {
        block().also { line(name, it) }
    } catch (e: RoleCentralFailure) {
        line(name, "fail ${e.code}")
        null
    } catch (e: IllegalStateException) {
        line(name, "error ${e.message}")
        null
    }

    companion object {
        /** contract/peripheral-role/gatt/lab.json 의 UUID. */
        val LAB = BleUuid(UUID.fromString("c3a70000-5b1e-4f7a-9c2d-37a1b2c3d400"))
        val LAB_TX = BleUuid(UUID.fromString("c3a70001-5b1e-4f7a-9c2d-37a1b2c3d400"))
        val LAB_RX = BleUuid(UUID.fromString("c3a70002-5b1e-4f7a-9c2d-37a1b2c3d400"))
    }
}
