package one.meshcore.transport.android

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import one.meshcore.connection.normalizeBleHandle

internal fun BluetoothAdapter.getNormalizedRemoteDevice(handle: String): BluetoothDevice =
    getRemoteDevice(normalizeBleHandle(handle))
