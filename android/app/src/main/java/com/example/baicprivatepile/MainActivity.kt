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
    private lateinit var startChargeButton: Button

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
            text = "私桩自动充电助手 0.7.0\n北汽 BJA12B3 · 手动启动版"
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
        startChargeButton = Button(this).apply {
            text = "手动启动充电（协议验证版）"
            isEnabled = false
            setOnClickListener { sendManualStart() }
        }
        root.addView(startChargeButton)
        root.addView(TextView(this).apply {
            text = "发现的设备（点击连接）"
            textSize = 15f
            setPadding(0, 12, 0, 4)
        })
        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceList)
        root.addView(TextView(this).apply {
            text = "FE60 特征值操作（通知与读取）"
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
            text = "说明：启动按钮按本机日志中捕获的官方 55 01 / 55 0D / 55 07 顺序发送；尚未抓到停止指令，因此不提供停止按钮。请确认车辆已连接且允许充电后再手动点击。"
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

    private fun wrapFrame(content: ByteArray, checksum: Int): ByteArray {
        val out = ByteArray(content.size + 6)
        out[0] = 0xFF.toByte()
        out[1] = 0xFF.toByte()
        out[2] = 0x00
        out[3] = content.size.toByte()
        content.copyInto(out, 4)
        out[out.size - 2] = checksum.toByte()
        out[out.size - 1] = 0x16
        return out
    }

    private fun sessionFrame(command: Int): ByteArray {
        val serial = "736202603300270".toByteArray(Charsets.US_ASCII)
        val c = java.util.Calendar.getInstance()
        val year = c.get(java.util.Calendar.YEAR)
        val content = ByteArray(28)
        var p = 0
        content[p++] = 0x55
        content[p++] = command.toByte()
        "1111".toByteArray(Charsets.US_ASCII).copyInto(content, p); p += 4
        serial.copyInto(content, p); p += serial.size
        content[p++] = (year shr 8).toByte()
        content[p++] = year.toByte()
        content[p++] = (c.get(java.util.Calendar.MONTH) + 1).toByte()
        content[p++] = c.get(java.util.Calendar.DAY_OF_MONTH).toByte()
        content[p++] = c.get(java.util.Calendar.HOUR_OF_DAY).toByte()
        content[p++] = c.get(java.util.Calendar.MINUTE).toByte()
        content[p] = c.get(java.util.Calendar.SECOND).toByte()
        val checksum = (content.sumOf { it.toInt() and 0xFF } + 0x77) and 0xFF
        return wrapFrame(content, checksum)
    }

    private fun sendManualStart() {
        val g = gatt ?: return log("尚未连接充电桩")
        val characteristic = g.getService(serviceId)?.getCharacteristic(txId)
            ?: return log("未找到 FE61 写入通道")
        if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0)
            return log("FE61 不支持带响应写入，已停止发送")
        startChargeButton.isEnabled = false
        val serial = "736202603300270".toByteArray(Charsets.US_ASCII)
        val startContent = ByteArray(25)
        var p = 0
        startContent[p++] = 0x55
        startContent[p++] = 0x07
        "1111".toByteArray(Charsets.US_ASCII).copyInto(startContent, p); p += 4
        p += 3
        serial.copyInto(startContent, p); p += serial.size
        startContent[p] = 0x00
        val packets = listOf(
            sessionFrame(0x01),
            sessionFrame(0x05),
            wrapFrame(byteArrayOf(0x55, 0x0D, 0x31, 0x31, 0x31, 0x31), 0x2C),
            sessionFrame(0x05),
            wrapFrame(startContent, 0x32)
        )
        log("用户点击手动启动；准备发送日志中捕获的启动序列（FE61）")
        Thread {
            try {
                packets.forEachIndexed { index, packet ->
                    val ok = if (Build.VERSION >= 33) {
                        g.writeCharacteristic(
                            characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            characteristic.value = packet
                            g.writeCharacteristic(characteristic)
                        }
                    }
                    log("发送第 ${index + 1}/${packets.size} 帧：提交=$ok 数据=${bytes(packet)}")
                    if (!ok) throw IllegalStateException("第 ${index + 1} 帧提交失败")
                    Thread.sleep(450)
                }
                log("启动序列已提交；请观察 FE62 返回的 AA 07 回复及充电状态通知")
            } catch (e: Exception) {
                log("启动序列发送失败：${e.message}")
            } finally {
                runOnUiThread { startChargeButton.isEnabled = true }
            }
        }.start()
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
                runOnUiThread { statusView.text = "未连接"; startChargeButton.isEnabled = false }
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
            runOnUiThread {
                statusView.text = if (service == null) "已连接，但未发现 FE60" else "已连接北汽 FE60"
                startChargeButton.isEnabled = service?.getCharacteristic(txId) != null
            }
            if (service?.getCharacteristic(characteristicIds["FE62"]) != null) subscribe("FE62")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            log("描述符写入完成：${descriptor.characteristic.uuid} CCCD status=$status")
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) {
            log("写入回调：${characteristic.uuid} status=$status")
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
