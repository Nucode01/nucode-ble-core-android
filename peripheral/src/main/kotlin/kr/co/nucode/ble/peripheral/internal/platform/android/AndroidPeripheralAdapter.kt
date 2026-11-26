package kr.co.nucode.ble.peripheral.internal.platform.android

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import kr.co.nucode.ble.AdapterState
import kr.co.nucode.ble.peripheral.internal.port.AdapterPort
import kr.co.nucode.ble.peripheral.internal.port.PeripheralRole

/** [AdapterPort] 의 Android 구현. 어댑터 조회와 `ACTION_STATE_CHANGED` 리시버를 소유한다. */
internal class AndroidPeripheralAdapter(private val context: Context) : AdapterPort {
    private val declared: Set<String> by lazy {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.toSet().orEmpty()
    }

    @Volatile
    private var onChanged: (() -> Unit)? = null

    // 시스템이 보내는 브로드캐스트라 API 33+ 의 RECEIVER_EXPORTED 플래그가 필요 없다(core AndroidAdapterSource 와 같음).
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) onChanged?.invoke()
        }
    }

    /** 매번 다시 얻는다. 블루투스가 꺼졌다 켜진 사이의 낡은 참조를 쓰지 않으려는 것이다. */
    fun bluetoothAdapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun bluetoothManager(): BluetoothManager? = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    override fun observe(roles: Set<PeripheralRole>): AdapterState {
        val adapter = bluetoothAdapter() ?: return AdapterState.Unsupported
        PeripheralPermissions.evaluate(
            sdkInt = Build.VERSION.SDK_INT,
            targetSdkInt = context.applicationInfo.targetSdkVersion,
            roles = roles,
            declared = declared,
            isGranted = { permission ->
                context.checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED
            },
        )?.let { return it }
        // core 와 같이 켜짐 여부만 본다. 켜지는 중 · 꺼지는 중은 PoweredOff 다.
        return if (adapter.isEnabled) AdapterState.Ready else AdapterState.PoweredOff
    }

    override fun startListening(onChanged: () -> Unit) {
        this.onChanged = onChanged
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    override fun stopListening() {
        onChanged = null
        runCatching { context.unregisterReceiver(receiver) }
    }
}
