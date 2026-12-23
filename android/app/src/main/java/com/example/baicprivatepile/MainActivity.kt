package com.example.baicprivatepile

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import java.util.UUID

class MainActivity : Activity() {
    private val serviceId = UUID.fromString("0000fe60-0000-1000-8000-00805f9b34fb")
    private val txId = UUID.fromString("0000fe61-0000-1000-8000-00805f9b34fb")
    private val notifyId = UUID.fromString("0000fe62-0000-1000-8000-00805f9b34fb")
    private val cccdId = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var selected: BluetoothDevice? = null
    private var scanning = false
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var connectButton: Button

    private fun log(message: String) {
        runOnUiThread { logView.append("\n" + message) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 20)
        }
        root.addView(TextView(this).apply {
            text = "北汽私桩助手"
            textSize = 25f
        })
        status = TextView(this).apply {
            text = "未连接"
            textSize = 16f
            setPadding(0, 14, 0, 14)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "扫描附近充电桩"
            setOnClickListener { requestBlePermissions() }
        })
        connectButton = Button(this).apply {
            text = "连接选中的设备"
            isEnabled = false
            setOnClickListener { connectSelected() }
        }
        root.addView(connectButton)
        root.addView(TextView(this).apply {
            text = "协议实验版：当前只扫描、连接和监听 FE62 通知；启动/停止控制尚未开放。"
            textSize = 13f
            setPadding(0, 10, 0, 10)
        })
        logView = TextView(this).apply { text = "设备与通信日志：" }
        root.addView(ScrollView(this).apply { addView(logView) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        scanner = manager.adapter.bluetoothLeScanner
    }

    private fun requestBlePermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = permissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startScan()
        else requestPermissions(missing.toTypedArray(), 100)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
        else log("蓝牙权限未获准")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = try {
                device.name ?: result.scanRecord?.deviceName ?: "未命名设备"
            } catch (_: SecurityException) { "未知设备" }
            if (name.contains("BAIC", true) || name.contains("XD", true)) {
                selected = device
                runOnUiThread { connectButton.isEnabled = true }
                log("候选设备：" + name + "，RSSI=" + result.rssi)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("扫描失败：" + errorCode)
        }
    }

    private fun startScan() {
        if (scanning) return
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            scanner = manager.adapter.bluetoothLeScanner
            scanner?.startScan(
                null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scanCallback
            )
            scanning = true
            status.text = "正在扫描"
            log("开始扫描 BAIC / XD 设备")
            window.decorView.postDelayed({ stopScan() }, 15000)
        } catch (e: Exception) { log("扫描异常：" + e.message) }
    }

    private fun stopScan() {
        if (!scanning) return
        try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
        scanning = false
        log("扫描结束")
    }

    private fun connectSelected() {
        stopScan()
        val device = selected ?: return
        try {
            gatt?.close()
            gatt = if (Build.VERSION.SDK_INT >= 23)
                device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            else device.connectGatt(this, false, gattCallback)
            status.text = "正在连接"
            log("正在连接设备")
        } catch (e: Exception) { log("连接异常：" + e.message) }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED &&
                statusCode == BluetoothGatt.GATT_SUCCESS) {
                log("GATT 已连接，发现服务")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("GATT 断开，状态码=" + statusCode)
                g.close()
                if (gatt === g) gatt = null
                runOnUiThread { status.text = "未连接" }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败：" + statusCode)
                return
            }
            val service = g.getService(serviceId)
            if (service == null) {
                log("未发现 FE60 服务")
                return
            }
            val tx = service.getCharacteristic(txId)
            val rx = service.getCharacteristic(notifyId)
            log("发现 FE60；FE61 写特征=" + (tx != null) +
                "；FE62 通知特征=" + (rx != null))
            if (rx != null) {
                val enabled = g.setCharacteristicNotification(rx, true)
                val descriptor = rx.getDescriptor(cccdId)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(
                            descriptor,
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            g.writeDescriptor(descriptor)
                        }
                    }
                }
                log("FE62 通知订阅请求：" + enabled)
            }
            runOnUiThread { status.text = "已连接 FE60（只读监测）" }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic
        ) {
            val bytes = characteristic.value ?: byteArrayOf()
            log("通知 " + characteristic.uuid + ": " +
                bytes.joinToString(" ") { "%02X".format(it) })
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            log("通知 " + characteristic.uuid + ": " +
                value.joinToString(" ") { "%02X".format(it) })
        }
    }

    override fun onDestroy() {
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        super.onDestroy()
    }
}
