package com.example.baicprivatepile

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.location.LocationManager
import android.provider.Settings
import android.view.ViewGroup
import android.widget.*
import java.nio.charset.Charset
import java.util.UUID

/** BLE protocol work-in-progress. A successful AA07 acknowledgement is NOT proof that AC charging began. */
class MainActivity : Activity() {
    private val serviceUuid = UUID.fromString("0000fe60-0000-1000-8000-00805f9b34fb")
    private val txUuid = UUID.fromString("0000fe61-0000-1000-8000-00805f9b34fb")
    private val notifyUuid = UUID.fromString("0000fe62-0000-1000-8000-00805f9b34fb")
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val handler = Handler(Looper.getMainLooper())
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var ready = false
    private var busy = false
    private var selected: BluetoothDevice? = null
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var scanButton: Button
    private lateinit var connectButton: Button
    private lateinit var startButton: Button
    private lateinit var pinInput: EditText
    private lateinit var serialInput: EditText
    private lateinit var deviceListView: ListView
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private val deviceLabels = mutableListOf<String>()
    private val discoveredDevices = linkedMapOf<String, BluetoothDevice>()

    private fun log(s: String) {
        runOnUiThread {
            logView.append("\n$s")
            (logView.parent as? ScrollView)?.post { (logView.parent as? ScrollView)?.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 18) }
        root.addView(TextView(this).apply { text = "北汽私桩助手 · 手动控制实验版"; textSize = 23f })
        status = TextView(this).apply { text = "未连接"; textSize = 16f; setPadding(0, 12, 0, 12) }
        root.addView(status)
        scanButton = Button(this).apply { text = "扫描附近充电桩"; setOnClickListener { ensurePermissionsAndScan() } }
        connectButton = Button(this).apply { text = "连接选中的设备"; isEnabled = false; setOnClickListener { connectSelected() } }
        root.addView(scanButton); root.addView(connectButton)
        deviceAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, deviceLabels)
        deviceListView = ListView(this).apply {
            adapter = deviceAdapter
            setOnItemClickListener { _, _, position, _ ->
                val key = discoveredDevices.keys.elementAtOrNull(position)
                selected = key?.let { discoveredDevices[it] }
                connectButton.isEnabled = selected != null
                selected?.let { status.text = "已选择：${it.address}" }
            }
        }
        root.addView(TextView(this).apply { text = "附近蓝牙设备（点击一项选择连接）"; textSize = 14f })
        root.addView(deviceListView, LinearLayout.LayoutParams(-1, (190 * resources.displayMetrics.density).toInt()))
        root.addView(TextView(this).apply { text = "充电桩口令（不会预填抓包中的口令）" })
        pinInput = EditText(this).apply { hint = "输入充电桩口令"; inputType = 2; isSingleLine = true }
        root.addView(pinInput)
        root.addView(TextView(this).apply { text = "设备编号" })
        serialInput = EditText(this).apply { setText("736202603300270"); isSingleLine = true }
        root.addView(serialInput)
        startButton = Button(this).apply {
            text = "开始充电（实验）"; isEnabled = false
            setOnClickListener { startChargingSequence() }
        }
        root.addView(startButton)
        root.addView(TextView(this).apply {
            text = "注意：启动协议来自一次官方 App 抓包的逆向还原，尚未在本程序中实桩验证。收到 AA 07 00 只表示命令得到应答，不代表车辆已实际充电。请确认车辆已正确插枪，首次测试全程有人看守。"
            textSize = 12f; setPadding(0, 8, 0, 8)
        })
        logView = TextView(this).apply { text = "通信日志："; textSize = 12f }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        scanner = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.bluetoothLeScanner
    }

    private fun requiredPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) arrayOf(
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION
    ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun ensurePermissionsAndScan() {
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 42) else startScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 42 && grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
        else log("未获得蓝牙权限，无法扫描")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = try { device.name ?: result.scanRecord?.deviceName ?: "未命名设备" } catch (_: SecurityException) { "蓝牙设备" }
            val address = try { device.address } catch (_: SecurityException) { "地址不可读" }
            val key = address
            if (!discoveredDevices.containsKey(key)) {
                discoveredDevices[key] = device
                deviceLabels.add("$name  |  $address  |  RSSI ${result.rssi} dBm")
                runOnUiThread { deviceAdapter.notifyDataSetChanged() }
                log("发现设备：$name / $address RSSI=${result.rssi} dBm")
            }
        }
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            log("批量扫描回调：${results.size} 台设备")
            results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
        }
        override fun onScanFailed(errorCode: Int) { log("扫描失败，系统错误码：$errorCode"); scanning = false }
    }

    private fun startScan() {
        if (scanning) return
        try {
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (!adapter.isEnabled) { log("手机蓝牙未开启"); return }
            scanner = adapter.bluetoothLeScanner
            val fineGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val locationEnabled = try {
                if (Build.VERSION.SDK_INT >= 28) getSystemService(LocationManager::class.java).isLocationEnabled
                else Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
            } catch (_: Exception) { false }
            log("诊断：Android ${Build.VERSION.SDK_INT}；扫描权限=${checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED}；精确定位权限=$fineGranted；系统定位开关=$locationEnabled")
            if (!locationEnabled) log("请打开三星手机快捷设置中的“位置/定位”后再扫描")
            if (scanner == null) { log("系统未提供 BLE 扫描器；请确认手机蓝牙已开启"); return }
            discoveredDevices.clear()
            deviceLabels.clear()
            deviceAdapter.notifyDataSetChanged()
            selected = null
            connectButton.isEnabled = false
            scanner?.startScan(null, ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
                .build(), scanCallback)
            scanning = true; log("开始全量 BLE 扫描：无名称/MAC/UUID 过滤；请先完全退出北京越野 App")
            scanButton.postDelayed({
                val count = discoveredDevices.size
                stopScan()
                if (count == 0) log("扫描 30 秒未收到任何设备广播")
                else log("扫描完成，共发现 $count 台设备")
            }, 30000)
        } catch (e: Exception) { log("扫描异常：${e.message}") }
    }

    private fun stopScan() {
        if (!scanning) return
        try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
        scanning = false; log("扫描结束")
    }

    private fun connectSelected() {
        stopScan()
        val device = selected ?: return
        try {
            ready = false; startButton.isEnabled = false
            gatt?.close()
            gatt = if (Build.VERSION.SDK_INT >= 23) device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                   else device.connectGatt(this, false, gattCallback)
            log("正在连接：${device.address}")
        } catch (e: Exception) { log("连接异常：${e.message}") }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && statusCode == BluetoothGatt.GATT_SUCCESS) {
                log("GATT 已连接，开始发现服务"); g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                ready = false; busy = false
                log("GATT 已断开（状态码 $statusCode）"); g.close(); if (gatt === g) gatt = null
                runOnUiThread { status.text = "未连接"; startButton.isEnabled = false }
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) { log("服务发现失败：$statusCode"); return }
            val service = g.getService(serviceUuid)
            if (service == null) { log("未发现 FE60 服务"); return }
            tx = service.getCharacteristic(txUuid)
            val rx = service.getCharacteristic(notifyUuid)
            log("发现 FE60；FE61=${tx != null}，FE62=${rx != null}")
            if (tx == null || rx == null) { log("缺少控制或通知特征"); return }
            g.setCharacteristicNotification(rx, true)
            val descriptor = rx.getDescriptor(cccdUuid)
            if (descriptor == null) { log("FE62 缺少 CCCD 描述符"); return }
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            else {
                @Suppress("DEPRECATION")
                run { descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(descriptor) }
            }
        }
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
            if (descriptor.uuid == cccdUuid && statusCode == BluetoothGatt.GATT_SUCCESS) {
                ready = true
                runOnUiThread { status.text = "已连接，FE62 通知已开启"; startButton.isEnabled = true }
                log("FE62 通知订阅成功；手动启动按钮已开放")
            } else log("通知订阅失败：$statusCode")
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, statusCode: Int) {
            if (characteristic.uuid == txUuid && busy) {
                if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                    writeCompleted = true
                    if (ackReceived) {
                        if (expectedResult != null && receivedResult != expectedResult) failSequence("收到 AA ${"%02X".format(expectedAck)}，返回码 ${"%02X".format(receivedResult)}，与抓包预期不符")
                        else continueSequenceAfterAck()
                    } else handler.postDelayed(ackTimeout, 4000)
                } else failSequence("蓝牙写入失败：$statusCode")
            }
        }
        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            onNotify(characteristic.value ?: byteArrayOf())
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            onNotify(value)
        }
    }

    private fun onNotify(value: ByteArray) {
        val hex = value.joinToString(" ") { "%02X".format(it) }
        log("FE62 通知：$hex")
        if (value.size >= 7 && value[0] == 0xFF.toByte() && value[1] == 0xFF.toByte() && value[4] == 0xAA.toByte()) {
            val command = value[5].toInt() and 0xFF
            val result = value[6].toInt() and 0xFF
            if (command == 0x07 && result == 0) log("充电桩已应答 AA 07 00；请以桩/车辆实际充电状态为准")
            if (command == 0x0D) log("认证指令应答：AA 0D ${"%02X".format(result)}")
            if (busy && command == expectedAck) {
                if (writeCompleted) {
                    handler.removeCallbacks(ackTimeout)
                    if (expectedResult != null && result != expectedResult) failSequence("收到 AA ${"%02X".format(command)}，返回码 ${"%02X".format(result)}，与抓包预期不符")
                    else continueSequenceAfterAck()
                } else {
                    ackReceived = true
                    receivedResult = result
                }
            }
        }
    }

    // Captured wire format: FF FF 00 <payload length> <payload> <(length+payload sum) mod 256> 16
    private fun frame(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size <= 255)
        val length = payload.size
        val checksum = (length + payload.sumOf { it.toInt() and 0xFF }) and 0xFF
        return byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00, length.toByte()) + payload + byteArrayOf(checksum.toByte(), 0x16)
    }

    private fun ascii(s: String) = s.toByteArray(Charset.forName("US-ASCII"))

    private fun startChargingSequence() {
        if (!ready || busy || gatt == null || tx == null) return
        val pin = pinInput.text.toString().trim()
        val serial = serialInput.text.toString().trim()
        if (pin.length != 4 || !pin.all { it in '0'..'9' }) { log("请填写 4 位数字口令"); return }
        if (serial.isEmpty() || !serial.all { it.isDigit() }) { log("设备编号格式不正确"); return }
        val now = java.util.Calendar.getInstance()
        val year = now.get(java.util.Calendar.YEAR)
        val datetime = byteArrayOf((year shr 8).toByte(), year.toByte(),
            (now.get(java.util.Calendar.MONTH) + 1).toByte(), now.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            now.get(java.util.Calendar.HOUR_OF_DAY).toByte(), now.get(java.util.Calendar.MINUTE).toByte(), now.get(java.util.Calendar.SECOND).toByte())
        val pinBytes = ascii(pin); val serialBytes = ascii(serial)
        val cmd01 = frame(byteArrayOf(0x55, 0x01) + pinBytes + serialBytes + datetime)
        val cmd05 = frame(byteArrayOf(0x55, 0x05) + pinBytes + serialBytes + datetime)
        val cmd0D = frame(byteArrayOf(0x55, 0x0D) + pinBytes)
        val cmd07 = frame(byteArrayOf(0x55, 0x07) + pinBytes + byteArrayOf(0, 0, 0) + serialBytes + byteArrayOf(0))
        busy = true; startButton.isEnabled = false
        sequence = listOf(cmd01, cmd05, cmd0D, cmd05, cmd07)
        sequenceIndex = 0
        log("开始执行抓包还原的五帧启动流程；请勿拔枪或离开现场")
        sendNextFrame()
    }

    private var sequence: List<ByteArray> = emptyList()
    private var expectedAcks = listOf(0x01, 0x05, 0x0D, 0x05, 0x07)
    private var expectedResults: List<Int?> = listOf(null, null, 0x02, null, 0x00)
    private var sequenceIndex = 0
    private var expectedAck = -1
    private var expectedResult: Int? = null
    private var writeCompleted = false
    private var ackReceived = false
    private var receivedResult = -1
    private val ackTimeout = Runnable { failSequence("等待 AA ${"%02X".format(expectedAck)} 应答超时；为避免错序已停止后续写入") }
    private fun sendNextFrame() {
        if (!busy || sequenceIndex !in sequence.indices) return
        val characteristic = tx ?: return failSequence("FE61 不可用")
        val bytes = sequence[sequenceIndex]
        val command = bytes.getOrNull(5)?.toInt()?.and(0xFF) ?: -1
        expectedAck = expectedAcks[sequenceIndex]
        expectedResult = expectedResults[sequenceIndex]
        writeCompleted = false; ackReceived = false; receivedResult = -1
        log("发送第 ${sequenceIndex + 1}/${sequence.size} 帧（55 ${"%02X".format(command)}，等待 AA ${"%02X".format(expectedAck)}）：${bytes.joinToString(" ") { "%02X".format(it) }}")
        val g = gatt ?: return failSequence("蓝牙连接已断开")
        val writeStatus = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            run { characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; characteristic.value = bytes; if (g.writeCharacteristic(characteristic)) BluetoothStatusCodes.SUCCESS else BluetoothStatusCodes.ERROR_UNKNOWN }
        }
        if (writeStatus != BluetoothStatusCodes.SUCCESS) failSequence("提交蓝牙写入失败：$writeStatus")
    }

    private fun continueSequenceAfterAck() {
        if (!busy) return
        handler.removeCallbacks(ackTimeout)
        sequenceIndex++
        if (sequenceIndex >= sequence.size) {
            busy = false
            runOnUiThread { startButton.isEnabled = ready }
            log("五帧命令均收到对应 FE62 应答。AA 07 00 仅代表桩端确认命令；仍需观察 AA 05 状态及车辆实际充电状态。")
        } else handler.postDelayed({ sendNextFrame() }, 250)
    }

    private fun failSequence(reason: String) {
        handler.removeCallbacks(ackTimeout)
        busy = false
        runOnUiThread { startButton.isEnabled = ready }
        log("启动流程中止：$reason")
    }

    override fun onDestroy() {
        stopScan(); handler.removeCallbacksAndMessages(null); gatt?.disconnect(); gatt?.close(); gatt = null
        super.onDestroy()
    }
}