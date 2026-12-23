package com.example.baicprivatepile

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.*
import java.util.UUID

class MainActivity : Activity() {
    private val serviceId = uuid("FE60")
    private val txId = uuid("FE61")
    private val cccdId = uuid("2902")
    private val characteristicIds = listOf("FE62", "FE63", "FE64").associateWith { uuid(it) }

    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var selected: BluetoothDevice? = null
    private var scanning = false
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var deviceList: LinearLayout

    private fun uuid(short: String) =
        UUID.fromString("0000${short.lowercase()}-0000-1000-8000-00805f9b34fb")

    private fun log(message: String) {
        runOnUiThread {
            logView.append("\n$message")
            (logView.parent as? ScrollView)?.post { (logView.parent as ScrollView).fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 22, 20, 16)
        }
        root.addView(TextView(this).apply {
            text = "私桩自动充电助手 0.6.0\n北汽 BJA12B3 · 蓝牙诊断版"
            textSize = 21f
        })
        statusView = TextView(this).apply {
            text = "未连接"
            textSize = 16f
            setPadding(0, 12, 0, 12)
        }
        root.addView(statusView)
        root.addView(Button(this).apply {
            text = "扫描北汽充电桩"
            setOnClickListener { requestBlePermissions() }
        })
        root.addView(Button(this).apply {
            text = "断开连接"
            setOnClickListener {
                gatt?.disconnect()
                log("用户请求断开连接")
            }
        })
        root.addView(TextView(this).apply {
            text = "发现的设备（点击连接）"
            textSize = 15f
            setPadding(0, 12, 0, 4)
        })
        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceList)
        root.addView(TextView(this).apply {
            text = "FE60 特征值操作（只读/订阅，不发送控制命令）"
            textSize = 15f
            setPadding(0, 14, 0, 6)
        })
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("FE62", "FE63", "FE64").forEach { id ->
            controls.addView(Button(this).apply {
                text = "订阅$id"
                textSize = 11f
                setOnClickListener { subscribe(id) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(controls)
        val reads = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("FE63", "FE64").forEach { id ->
            reads.addView(Button(this).apply {
                text = "读取$id"
                setOnClickListener { readCharacteristic(id) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(reads)
        root.addView(TextView(this).apply {
            text = "GATT 服务与特征值 / 通信日志"
            textSize = 15f
            setPadding(0, 14, 0, 6)
        })
        logView = TextView(this).apply {
            textSize = 12f
            text = "日志已就绪。连接后先订阅通知，再观察充电状态上报。"
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(TextView(this).apply {
            text = "安全说明：本版本只扫描、连接、读取和订阅；不会写入 FE61，也不会启动、停止或修改充电桩。"
            textSize = 11f
            setPadding(0, 8, 0, 0)
        })
        setContentView(root)
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        scanner = manager.adapter.bluetoothLeScanner
    }

    private fun requestBlePermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startScan() else requestPermissions(missing.toTypedArray(), 100)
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
            val name = try { device.name ?: result.scanRecord?.deviceName ?: "未命名设备" }
            catch (_: SecurityException) { "未知设备" }
            if (name.contains("BAIC", true) || name.contains("XD", true)) {
                runOnUiThread {
                    val button = Button(this@MainActivity).apply {
                        text = "$name\n${device.address}  ${result.rssi} dBm"
                        setOnClickListener { selected = device; connectSelected() }
                    }
                    if (deviceList.childCount == 0 || (deviceList.getChildAt(0) as? Button)?.tag != device.address) {
                        button.tag = device.address
                        deviceList.addView(button, 0)
                    }
                }
            }
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("扫描失败，错误码=$errorCode")
        }
    }

    private fun startScan() {
        if (scanning) return
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            scanner = manager.adapter.bluetoothLeScanner
            deviceList.removeAllViews()
            scanner?.startScan(null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scanCallback)
            scanning = true
            statusView.text = "正在扫描附近设备"
            log("开始全量扫描，筛选 BAIC / XD 名称")
            window.decorView.postDelayed({ stopScan() }, 20000)
        } catch (e: Exception) { log("扫描异常：${e.message}") }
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
            statusView.text = "正在连接 ${device.address}"
            log("正在连接 ${device.address}")
        } catch (e: Exception) { log("连接异常：${e.message}") }
    }

    private fun subscribe(id: String) {
        val g = gatt ?: return log("尚未连接")
        val characteristic = g.getService(serviceId)?.getCharacteristic(characteristicIds[id])
            ?: return log("$id 特征值未找到（请检查 FE60 服务发现日志）")
        val properties = characteristic.properties
        val supportsNotify = properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        val supportsIndicate = properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        if (!supportsNotify && !supportsIndicate) {
            log("$id 不支持 NOTIFY/INDICATE，属性=0x${properties.toString(16)}")
            return
        }
        val local = g.setCharacteristicNotification(characteristic, true)
        val descriptor = characteristic.getDescriptor(cccdId)
        if (descriptor == null) return log("$id 缺少 CCCD 0x2902 描述符")
        val value = if (supportsNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                   else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run { descriptor.value = value; g.writeDescriptor(descriptor) }
        }
        log("$id 本地通知开关=$local；CCCD 写入请求=$started；属性=0x${properties.toString(16)}")
    }

    private fun readCharacteristic(id: String) {
        val g = gatt ?: return log("尚未连接")
        val characteristic = g.getService(serviceId)?.getCharacteristic(characteristicIds[id])
            ?: return log("$id 特征值未找到")
        if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0)
            return log("$id 不支持 READ，属性=0x${characteristic.properties.toString(16)}")
        val result = if (Build.VERSION.SDK_INT >= 33) g.readCharacteristic(characteristic)
                     else {
                         @Suppress("DEPRECATION")
                         g.readCharacteristic(characteristic)
                     }
        log("$id 读取请求已提交=$result")
    }

    private fun bytes(value: ByteArray?): String =
        value?.joinToString(" ") { "%02X".format(it) } ?: "(空)"

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && statusCode == BluetoothGatt.GATT_SUCCESS) {
                log("GATT 已连接，开始发现服务")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("GATT 断开，状态码=$statusCode")
                g.close()
                if (gatt === g) gatt = null
                runOnUiThread { statusView.text = "未连接" }
            } else log("连接状态变化：status=$statusCode state=$newState")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) return log("服务发现失败：$statusCode")
            val lines = g.services.joinToString("\n") { service ->
                "服务 ${service.uuid}: " + service.characteristics.joinToString { c ->
                    "${c.uuid} [属性=0x${c.properties.toString(16)}]"
                }
            }
            log("GATT 服务发现完成：\n$lines")
            val service = g.getService(serviceId)
            if (service == null) log("未发现 FE60 服务")
            else {
                log("FE60 核对：FE61=${service.getCharacteristic(txId) != null}; " +
                    "FE62=${service.getCharacteristic(characteristicIds["FE62"]) != null}; " +
                    "FE63=${service.getCharacteristic(characteristicIds["FE63"]) != null}; " +
                    "FE64=${service.getCharacteristic(characteristicIds["FE64"]) != null}")
            }
            runOnUiThread { statusView.text = if (service == null) "已连接，但未发现 FE60" else "已连接北汽 FE60（诊断模式）" }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            log("描述符写入完成：${descriptor.characteristic.uuid} CCCD status=$status")
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            log("读取完成：${characteristic.uuid} status=$status data=${bytes(characteristic.value)}")
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            log("读取完成：${characteristic.uuid} status=$status data=${bytes(value)}")
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            log("收到通知：${characteristic.uuid} data=${bytes(characteristic.value)}")
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            log("收到通知：${characteristic.uuid} data=${bytes(value)}")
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
