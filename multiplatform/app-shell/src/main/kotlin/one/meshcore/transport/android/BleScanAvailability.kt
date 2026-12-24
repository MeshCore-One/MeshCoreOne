package one.meshcore.transport.android

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.normalizeBleHandle
import java.util.concurrent.atomic.AtomicBoolean

internal fun bleScanAvailability(
    scanPermissionGranted: Boolean,
    adapterEnabled: Boolean,
    locationServicesEnabled: Boolean = true,
): BleAvailability = when {
    !scanPermissionGranted -> BleAvailability.UNAUTHORIZED
    !adapterEnabled -> BleAvailability.POWERED_OFF
    !locationServicesEnabled -> BleAvailability.LOCATION_SERVICES_OFF
    else -> BleAvailability.READY
}

internal fun Context.hasBleScanPermission(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    }
    return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
}

internal fun Context.isBleLocationServiceEnabled(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
    val locationManager = getSystemService(LocationManager::class.java) ?: return false
    return LocationManagerCompat.isLocationEnabled(locationManager)
}

@SuppressLint("MissingPermission")
fun Context.isBleDeviceBonded(deviceId: String): Boolean {
    if (!hasBleConnectPermission()) return false
    val normalized = normalizeBleHandle(deviceId)
    if (normalized.isEmpty()) return false
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return false
    return runCatching { adapter.getNormalizedRemoteDevice(normalized).bondState == BluetoothDevice.BOND_BONDED }
        .getOrDefault(false)
}

fun Context.hasBleConnectPermission(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}

fun Context.bluetoothAdapterEnabled(): Boolean =
    getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

fun Context.observeBluetoothAdapterState(onChanged: () -> Unit): AutoCloseable {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_OFF) {
                        onChanged()
                    }
                }
                LocationManager.MODE_CHANGED_ACTION -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                        onChanged()
                    }
                }
            }
        }
    }
    val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
    }
    // Bluetooth broadcasts come from the com.android.bluetooth UID, so the receiver must be exported.
    ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    val closed = AtomicBoolean(false)
    return AutoCloseable {
        if (closed.compareAndSet(false, true)) {
            runCatching { unregisterReceiver(receiver) }
        }
    }
}
