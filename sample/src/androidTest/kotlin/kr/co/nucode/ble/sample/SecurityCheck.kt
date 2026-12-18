package kr.co.nucode.ble.sample

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import java.util.UUID
import kr.co.nucode.ble.BleUuid

/** 속성 암호화 권한 기기 확인의 sec 서비스. iOS 대상과 Android 대상이 같은 UUID 를 쓴다. */
internal object SecurityCheck {
    val SEC = BleUuid(UUID.fromString("c3a70100-5b1e-4f7a-9c2d-37a1b2c3d400"))

    /** 읽기 · 쓰기 모두 Encrypted. 처음 값 A0. */
    val SEC_A = BleUuid(UUID.fromString("c3a70101-5b1e-4f7a-9c2d-37a1b2c3d400"))

    /** Read + Notify, 읽기 · 구독 Encrypted. 처음 값 B0. */
    val SEC_B = BleUuid(UUID.fromString("c3a70102-5b1e-4f7a-9c2d-37a1b2c3d400"))

    /** Read + Notify, 세 보안 모두 Open. 대조군. 처음 값 C0. */
    val SEC_C = BleUuid(UUID.fromString("c3a70103-5b1e-4f7a-9c2d-37a1b2c3d400"))

    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /**
     * 페어링 요청과 본딩 상태 바뀜을 [log] 로 넘긴다. 페어링 창은 누르지 않는다.
     * 돌려준 함수를 부르면 등록을 푼다.
     */
    fun watchPairing(context: Context, log: (step: String, value: String) -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                when (intent.action) {
                    BluetoothDevice.ACTION_PAIRING_REQUEST -> log(
                        "pairingRequest",
                        "${device?.address} variant ${intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)}",
                    )
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> log(
                        "bondState",
                        "${device?.address} ${bondName(intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1))}" +
                            "->${bondName(intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1))}",
                    )
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        return { runCatching { context.unregisterReceiver(receiver) } }
    }

    fun bondName(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "NONE"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_BONDED -> "BONDED"
        else -> "$state"
    }
}
