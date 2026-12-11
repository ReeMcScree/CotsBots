package com.cotsbots.capstoneproject

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import java.util.UUID

/**
 * Bluetooth LE link to the DFRobot RoMeo BLE / Bluno board.
 *
 * Connects to a PAIRED device (bondedDevices), matching the approach that works
 * for the team: pair the robot once in Android Settings, then this connects to it
 * directly by name — no scanning. This is more reliable than scanning on these boards.
 *
 * Exposes status via [onStatus].
 */
class RobotBleManager(private val context: Context) {

    companion object {
        private const val TAG = "COTSBOTS_BLE"
        val SERVICE_UUID: UUID = UUID.fromString("0000dfb0-0000-1000-8000-00805f9b34fb")
        val CHAR_UUID: UUID = UUID.fromString("0000dfb1-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    var onStatus: ((String) -> Unit)? = null

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var gatt: BluetoothGatt? = null
    private var commandChar: BluetoothGattCharacteristic? = null

    var isConnected: Boolean = false
        private set

    private fun hasConnectPerm() =
        ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

    /**
     * Find a paired RoMeo BLE / Bluno among bonded devices and connect to it.
     * Pair the robot once in Android Settings first.
     */
    fun connectToPairedRobot() {
        val a = adapter
        if (a == null || !a.isEnabled) { onStatus?.invoke("BT: Enable Bluetooth"); return }
        if (!hasConnectPerm()) { onStatus?.invoke("BT: Need permission"); return }

        val bonded = try { a.bondedDevices } catch (e: SecurityException) { null }
        if (bonded.isNullOrEmpty()) {
            onStatus?.invoke("BT: No paired device — pair robot in Settings")
            return
        }

        // Pick the robot: name contains bluno / romeo / dfrobot, or has the DFRobot service.
        val robot = bonded.firstOrNull { d ->
            val name = try { d.name } catch (e: SecurityException) { null }
            name != null && (
                    name.contains("bluno", true) ||
                            name.contains("romeo", true) ||
                            name.contains("dfrobot", true) ||
                            name == "4"
                    )
        } ?: bonded.first()  // fallback: first paired device

        val shownName = try { robot.name } catch (e: SecurityException) { "robot" }
        onStatus?.invoke("BT: Connecting to $shownName…")
        connect(robot)
    }

    private fun connect(device: BluetoothDevice) {
        disconnect()
        if (!hasConnectPerm()) return
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.e(TAG, "connect: ${e.message}")
            onStatus?.invoke("BT: Permission error")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!hasConnectPerm()) return
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    onStatus?.invoke("BT: Discovering…")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    isConnected = false
                    commandChar = null
                    onStatus?.invoke("BT: Disconnected — tap reconnect")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!hasConnectPerm()) return
            if (status != BluetoothGatt.GATT_SUCCESS) { onStatus?.invoke("BT: Discovery failed"); return }
            val ch = g.getService(SERVICE_UUID)?.getCharacteristic(CHAR_UUID)
            commandChar = ch
            if (ch != null) {
                g.setCharacteristicNotification(ch, true)
                val desc = ch.getDescriptor(CCCD_UUID)
                if (desc != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(desc)
                    }
                }
                isConnected = true
                onStatus?.invoke("BT: Connected ✓")
            } else {
                onStatus?.invoke("BT: Robot service not found")
            }
        }
    }

    /** Send a motion command like "180,180,1000". Newline is appended. */
    fun sendCommand(command: String) {
        val ch = commandChar
        val g = gatt
        if (!isConnected || ch == null || g == null) {
            Log.d(TAG, "BLE not ready — would send: $command")
            return
        }
        if (!hasConnectPerm()) return
        try {
            val data = (command + "\n").toByteArray()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            } else {
                @Suppress("DEPRECATION")
                ch.value = data
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
            Log.d(TAG, "Sent: $command")
        } catch (e: SecurityException) {
            Log.e(TAG, "sendCommand: ${e.message}")
        }
    }

    /** Called by the RECONNECT button. */
    fun reconnect() {
        disconnect()
        connectToPairedRobot()
    }

    /** Kept for API compatibility with MainActivity's startScan() call. */
    fun startScan() = connectToPairedRobot()

    fun disconnect() {
        if (hasConnectPerm()) {
            try { gatt?.disconnect(); gatt?.close() } catch (e: SecurityException) {}
        }
        gatt = null
        commandChar = null
        isConnected = false
    }
}