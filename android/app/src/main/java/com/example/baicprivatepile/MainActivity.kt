package com.example.baicprivatepile

import android.Manifest
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.location.LocationManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.ArrayDeque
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
    private val monitorCharacteristics = linkedMapOf<String, BluetoothGattCharacteristic>()
    private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val pendingReadQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var fe62NotifyReady = false
    private var readInProgress = false
    private var statusQueryPending = false
    private var diagnosticHandshakePending = false
    private var diagnosticHandshakeWriteDone = false
    private var diagnosticHandshakeAckReceived = false
    private val diagnosticHandshakeTimeout = Runnable {
        diagnosticHandshakePending = false
        log("等待 AA01 初始化应答超时；未发送 55 05，也未执行启动命令")
    }
    private val statusQueryTimeout = Runnable { statusQueryPending = false; log("等待 AA05 状态响应超时；未执行启动命令") }
    private val logBuffer = StringBuilder()
    private var scanning = false
    private var ready = false
    private var busy = false
    private var selected: BluetoothDevice? = null
    private lateinit var status: TextView
    private lateinit var chargeStateView: TextView
    private lateinit var logView: TextView
    private lateinit var scanButton: Button
    private lateinit var connectButton: Button
    private lateinit var startButton: Button
    private lateinit var pinInput: EditText
    private lateinit var serialInput: EditText
    private lateinit var readStatusButton: Button
    private lateinit var handshakeQueryButton: Button
    private lateinit var exportButton: Button
    private lateinit var autoStartCheckBox: CheckBox
    private lateinit var deviceListView: ListView
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private val deviceLabels = mutableListOf<String>()
    private val discoveredDevices = linkedMapOf<String, BluetoothDevice>()
    // Opt-in only: require an observed unplugged baseline before a new plug-in transition.
    private var autoStartEnabled = false
    private var sawUnpluggedSinceArm = false
    private var pluggedStableCount = 0
    private var autoStartedThisSession = false
    private var autoStartPending = false
    private val autoStartRunnable = Runnable {
        autoStartPending = false
        if (autoStartEnabled && ready && !busy && !autoStartedThisSession) {
            autoStartedThisSession = true
            log("自动启动最终检查通过；本次插枪会话已锁定，禁止重复启动")
            startChargingSequence(automatic = true)
        } else log("自动启动任务已取消或条件不满足；未发送启动帧")
    }
    private val autoPollRunnable = object : Runnable {
        override fun run() {
            if (autoStartEnabled && ready && !busy && !diagnosticHandshakePending && !statusQueryPending) {
                startHandshakeStatusQuery()
            } else if (autoStartEnabled && ready) {
                handler.postDelayed(this, 2000)
            }
        }
    }
    private fun scheduleAutoPoll(delayMs: Long = 5000) {
        if (!autoStartEnabled || !ready) return
        handler.removeCallbacks(autoPollRunnable)
        handler.postDelayed(autoPollRunnable, delayMs)
    }

    private fun log(s: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$stamp  $s"
        synchronized(logBuffer) {
            logBuffer.append(line).append('\n')
            if (logBuffer.length > 180_000) {
                val cut = logBuffer.indexOf("\n", logBuffer.length - 150_000)
                if (cut > 0) logBuffer.delete(0, cut + 1)
            }
        }
        runOnUiThread {
            logView.append("\n$line")
            (logView.parent as? ScrollView)?.post { (logView.parent as? ScrollView)?.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun exportLogs() {
        val content = synchronized(logBuffer) { logBuffer.toString() }
        if (content.isBlank()) { log("日志为空"); return }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "北汽充电桩 BLE 通信日志")
            putExtra(Intent.EXTRA_TEXT, content)
        }
        startActivity(Intent.createChooser(send, "导出通信日志"))
    }

    private fun characteristicName(c: BluetoothGattCharacteristic) = c.uuid.toString().substring(4, 8).uppercase()

    private fun subscribeNextCharacteristic(g: BluetoothGatt) {
        if (notifyQueue.isEmpty()) {
            ready = fe62NotifyReady
            runOnUiThread {
                status.text = if (ready) "已连接，FE62 通知已开启" else "FE62 通知未开启，不能手动启动"
                startButton.isEnabled = ready
            }
            log("通知订阅队列完成；FE62=" + if (fe62NotifyReady) "已订阅" else "未订阅")
            if (ready && autoStartEnabled) scheduleAutoPoll(500)
            return
        }
        val c = notifyQueue.removeFirst()
        val short = characteristicName(c)
        try {
            val localOk = g.setCharacteristicNotification(c, true)
            val descriptor = c.getDescriptor(cccdUuid)
            if (!localOk || descriptor == null) {
                log("$short 本地订阅失败或缺少 CCCD；跳过")
                subscribeNextCharacteristic(g); return
            }
            val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            log("正在订阅 $short")
            if (Build.VERSION.SDK_INT >= 33) {
                val result = g.writeDescriptor(descriptor, value)
                if (result != BluetoothStatusCodes.SUCCESS) {
                    log("$short 订阅请求失败：" + result); subscribeNextCharacteristic(g)
                }
            } else {
                @Suppress("DEPRECATION")
                run {
                    descriptor.value = value
                    if (!g.writeDescriptor(descriptor)) {
                        log("$short 订阅请求未提交"); subscribeNextCharacteristic(g)
                    }
                }
            }
        } catch (e: Exception) {
            log("$short 订阅异常：" + e.message); subscribeNextCharacteristic(g)
        }
    }

    private fun readNextCharacteristic(g: BluetoothGatt) {
        if (pendingReadQueue.isEmpty()) {
            readInProgress = false; log("可读状态特征读取完成"); return
        }
        val c = pendingReadQueue.removeFirst()
        val short = characteristicName(c)
        try {
            if (!g.readCharacteristic(c)) {
                log("$short 读取请求未提交"); handler.postDelayed({ readNextCharacteristic(g) }, 180)
            } else log("正在读取 $short")
        } catch (e: Exception) {
            log("$short 读取异常：" + e.message); handler.postDelayed({ readNextCharacteristic(g) }, 180)
        }
    }

    private fun onRead(c: BluetoothGattCharacteristic, value: ByteArray, statusCode: Int) {
        val short = characteristicName(c)
        if (statusCode == BluetoothGatt.GATT_SUCCESS) {
            log("读取 " + short + " 成功（" + value.size + " 字节）：" + value.toHexString())
            if (value.isEmpty()) log(short + " 读取成功但返回空数据；不能据此判断插枪状态")
        } else {
            // Android may expose a stale characteristic.value on a failed read; never interpret it.
            log("读取 " + short + " 失败，GATT 状态码=" + statusCode + "；本次返回值作废" +
                if (statusCode == 2) "（GATT_READ_NOT_PERMITTED）" else "")
        }
        if (readInProgress) handler.postDelayed({ gatt?.let { readNextCharacteristic(it) } }, 180)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int = 18, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun sectionTitle(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 16f
        setTextColor(Color.rgb(25, 39, 58))
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(8), 0, dp(10))
    }

    private fun styledButton(value: String, primary: Boolean = false): Button =
        Button(this).apply {
            text = value
            textSize = 14f
            isAllCaps = false
            setTextColor(if (primary) Color.WHITE else Color.rgb(31, 55, 82))
            background = rounded(if (primary) Color.rgb(27, 105, 190) else Color.rgb(232, 239, 247), 14)
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 主界面只保留充电桩连接状态、实际充电状态和手动启动按钮。
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(24))
            setBackgroundColor(Color.rgb(244, 247, 251))
        }
        val pageScroll = ScrollView(this).apply { isFillViewport = true; addView(page) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.rgb(18, 43, 72), 22)
            setPadding(dp(20), dp(22), dp(20), dp(22))
        }
        header.addView(TextView(this).apply {
            text = "私桩助手"
            textSize = 25f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        header.addView(TextView(this).apply {
            text = "北汽 BJA12B3"
            textSize = 14f
            setTextColor(Color.rgb(202, 218, 235))
            setPadding(0, dp(5), 0, 0)
        })
        page.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })

        val stateCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 20, Color.rgb(225, 232, 240))
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        stateCard.addView(TextView(this).apply {
            text = "充电桩连接状态"
            textSize = 13f
            setTextColor(Color.rgb(105, 121, 139))
        })
        status = TextView(this).apply {
            text = "尚未连接"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(31, 55, 82))
            setPadding(0, dp(6), 0, dp(16))
        }
        stateCard.addView(status)
        stateCard.addView(View(this).apply { setBackgroundColor(Color.rgb(232, 237, 243)) },
            LinearLayout.LayoutParams(-1, dp(1)))
        stateCard.addView(TextView(this).apply {
            text = "充电桩当前状态"
            textSize = 13f
            setTextColor(Color.rgb(105, 121, 139))
            setPadding(0, dp(14), 0, dp(4))
        })
        chargeStateView = TextView(this).apply {
            text = "等待连接并读取状态"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(31, 55, 82))
        }
        stateCard.addView(chargeStateView)
        page.addView(stateCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(18) })

        startButton = styledButton("开启充电", true).apply {
            textSize = 17f
            minHeight = dp(58)
            isEnabled = false
            setOnClickListener { startChargingSequence() }
        }
        page.addView(startButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        val settingsButton = styledButton("设置与诊断").apply {
            setOnClickListener {
                val settingsContent = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(8), dp(16), dp(16))
                }
                settingsContent.addView(sectionTitle("蓝牙连接"))
                scanButton = styledButton("扫描附近充电桩", true).apply {
                    setOnClickListener { ensurePermissionsAndScan() }
                }
                connectButton = styledButton("连接选中的设备").apply {
                    isEnabled = false
                    setOnClickListener { connectSelected() }
                }
                settingsContent.addView(scanButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                settingsContent.addView(connectButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                settingsContent.addView(TextView(this@MainActivity).apply {
                    text = "附近蓝牙设备 · 点击设备后连接"
                    textSize = 13f
                    setTextColor(Color.rgb(105, 121, 139))
                })
                deviceAdapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, deviceLabels)
                deviceListView = ListView(this@MainActivity).apply {
                    adapter = deviceAdapter
                    divider = null
                    setOnItemClickListener { _, _, position, _ ->
                        val key = discoveredDevices.keys.elementAtOrNull(position)
                        selected = key?.let { discoveredDevices[it] }
                        connectButton.isEnabled = selected != null
                        selected?.let { status.text = "已选择设备：" + it.address }
                    }
                }
                settingsContent.addView(deviceListView, LinearLayout.LayoutParams(-1, dp(145)).apply { bottomMargin = dp(14) })

                settingsContent.addView(sectionTitle("设备参数"))
                settingsContent.addView(TextView(this@MainActivity).apply {
                    text = "充电桩口令（4 位数字）"
                    textSize = 13f
                    setTextColor(Color.rgb(76, 94, 114))
                })
                pinInput = EditText(this@MainActivity).apply {
                    hint = "输入充电桩口令"
                    inputType = 2
                    isSingleLine = true
                    textSize = 16f
                    setPadding(dp(12), 0, dp(12), 0)
                    background = rounded(Color.rgb(246, 248, 251), 12, Color.rgb(220, 228, 237))
                }
                settingsContent.addView(pinInput, LinearLayout.LayoutParams(-1, dp(50)).apply { bottomMargin = dp(10) })
                settingsContent.addView(TextView(this@MainActivity).apply {
                    text = "设备编号"
                    textSize = 13f
                    setTextColor(Color.rgb(76, 94, 114))
                })
                serialInput = EditText(this@MainActivity).apply {
                    setText("736202603300270")
                    isSingleLine = true
                    textSize = 16f
                    setPadding(dp(12), 0, dp(12), 0)
                    background = rounded(Color.rgb(246, 248, 251), 12, Color.rgb(220, 228, 237))
                }
                settingsContent.addView(serialInput, LinearLayout.LayoutParams(-1, dp(50)).apply { bottomMargin = dp(8) })

                autoStartCheckBox = CheckBox(this@MainActivity).apply {
                    text = "自动监测插枪并尝试启动（手机需持续连接）"
                    textSize = 14f
                    setTextColor(Color.rgb(43, 61, 81))
                    isChecked = false
                    setOnCheckedChangeListener { _, checked ->
                        autoStartEnabled = checked
                        handler.removeCallbacks(autoPollRunnable)
                        pluggedStableCount = 0
                        sawUnpluggedSinceArm = false
                        autoStartedThisSession = false
                        autoStartPending = false
                        handler.removeCallbacks(autoStartRunnable)
                        if (checked) {
                            log("自动监测已开启：需先确认未插枪，再连续两次确认插枪才启动")
                            if (ready) scheduleAutoPoll(300) else log("请先连接充电桩")
                        } else log("自动充电监测已关闭")
                    }
                }
                settingsContent.addView(autoStartCheckBox)

                settingsContent.addView(sectionTitle("高级诊断"))
                readStatusButton = styledButton("查询桩状态").apply { setOnClickListener { sendStatusQuery() } }
                handshakeQueryButton = styledButton("初始化握手后查询（不启动）").apply { setOnClickListener { startHandshakeStatusQuery() } }
                exportButton = styledButton("导出通信日志").apply { setOnClickListener { exportLogs() } }
                settingsContent.addView(readStatusButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
                settingsContent.addView(handshakeQueryButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
                settingsContent.addView(exportButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

                settingsContent.addView(TextView(this@MainActivity).apply {
                    text = "实时通信日志"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.rgb(31, 55, 82))
                    setPadding(0, dp(4), 0, dp(6))
                })
                logView = TextView(this@MainActivity).apply {
                    text = "等待操作…"
                    textSize = 11f
                    setTextColor(Color.rgb(205, 219, 234))
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                val logScroll = ScrollView(this@MainActivity).apply {
                    background = rounded(Color.rgb(20, 31, 45), 14)
                    addView(logView)
                }
                settingsContent.addView(logScroll, LinearLayout.LayoutParams(-1, dp(210)).apply { bottomMargin = dp(12) })

                settingsContent.addView(TextView(this@MainActivity).apply {
                    text = "说明：本程序通过手机蓝牙控制充电桩，不会修改充电桩固件，也不是桩端永久即插即充。AA 07 00 仅代表桩端应答，不代表车辆已实际充电。首次测试请全程有人看守。"
                    textSize = 12f
                    setTextColor(Color.rgb(111, 83, 43))
                    background = rounded(Color.rgb(255, 247, 231), 12)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                })

                val scroll = ScrollView(this@MainActivity).apply {
                    isFillViewport = true
                    addView(settingsContent)
                }
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("设置与诊断")
                    .setView(scroll)
                    .setPositiveButton("完成", null)
                    .show()
            }
        }
        page.addView(settingsButton, LinearLayout.LayoutParams(-1, -2))

        setContentView(pageScroll)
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
            ready = false; fe62NotifyReady = false; startButton.isEnabled = false
            monitorCharacteristics.clear(); notifyQueue.clear(); pendingReadQueue.clear()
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
                handler.removeCallbacks(autoPollRunnable)
                log("GATT 已断开（状态码 $statusCode）"); g.close(); if (gatt === g) gatt = null
                runOnUiThread {
                    status.text = "未连接"
                    chargeStateView.text = "充电状态：设备未连接"
                    startButton.isEnabled = false
                }
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            if (statusCode != BluetoothGatt.GATT_SUCCESS) { log("服务发现失败：$statusCode"); return }
            val service = g.getService(serviceUuid)
            if (service == null) { log("未发现 FE60 服务"); return }
            tx = service.getCharacteristic(txUuid)
            monitorCharacteristics.clear(); notifyQueue.clear(); fe62NotifyReady = false
            log("发现 FE60；FE61 写入特征=" + (tx != null))
            service.characteristics.forEach { c ->
                val short = characteristicName(c); val p = c.properties
                val labels = mutableListOf<String>()
                if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) labels.add("READ")
                if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) labels.add("WRITE")
                if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) labels.add("WRITE_NO_RESPONSE")
                if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) labels.add("NOTIFY")
                if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) labels.add("INDICATE")
                log("特征 $short 属性：" + labels.joinToString().ifBlank { "无" })
                if (short in listOf("FE62", "FE63", "FE64")) {
                    monitorCharacteristics[short] = c
                    if (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) notifyQueue.addLast(c)
                }
            }
            if (tx == null) { log("缺少 FE61 控制写入特征"); return }
            if (notifyQueue.isEmpty()) {
                log("FE62/FE63/FE64 均未声明通知属性；不会擅自写入状态特征")
                ready = false; return
            }
            log("开始顺序订阅可通知的 FE62/FE63/FE64")
            subscribeNextCharacteristic(g)
        }
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
            if (descriptor.uuid == cccdUuid) {
                val short = characteristicName(descriptor.characteristic)
                if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                    log("$short 通知订阅成功")
                    if (short == "FE62") fe62NotifyReady = true
                } else log("$short 通知订阅失败：$statusCode")
                subscribeNextCharacteristic(g)
            }
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, statusCode: Int) {
            if (characteristic.uuid == txUuid && diagnosticHandshakePending) {
                if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                    diagnosticHandshakeWriteDone = true
                    log("55 01 初始化帧写入成功，等待 AA01 应答")
                    finishDiagnosticHandshakeIfReady()
                } else {
                    diagnosticHandshakePending = false
                    handler.removeCallbacks(diagnosticHandshakeTimeout)
                    log("55 01 初始化帧写入失败：" + statusCode + "；未继续查询")
                }
            }
            if (characteristic.uuid == txUuid && statusQueryPending) {
                statusQueryPending = false
                handler.removeCallbacks(statusQueryTimeout)
                if (statusCode == BluetoothGatt.GATT_SUCCESS) log("55 05 查询写入成功，等待 AA05") else log("55 05 查询写入失败：" + statusCode)
            }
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
            onNotify(characteristic.uuid, characteristic.value ?: byteArrayOf())
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            onNotify(characteristic.uuid, value)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, statusCode: Int) {
            onRead(characteristic, value, statusCode)
        }
        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, statusCode: Int) {
            onRead(characteristic, characteristic.value ?: byteArrayOf(), statusCode)
        }
    }

    private fun onNotify(uuid: UUID, value: ByteArray) {
        val short = uuid.toString().substring(4, 8).uppercase()
        log("$short 通知：" + value.toHexString())
        if (uuid == notifyUuid && value.size >= 7 && value[0] == 0xFF.toByte() && value[1] == 0xFF.toByte() && value[4] == 0xAA.toByte()) {
            val command = value[5].toInt() and 0xFF
            val result = value[6].toInt() and 0xFF
            if (command == 0x01 && diagnosticHandshakePending) {
                diagnosticHandshakeAckReceived = true
                log("收到 AA01 初始化应答")
                finishDiagnosticHandshakeIfReady()
            }
            if (command == 0x05 && value.size >= 10) {
                // AA05 first fragment: offsets 8 and 9 are retained for diagnostics.
                // Offset 9 values 00/01 were verified against unplugged/plugged;
                // 02 was observed while the user's vehicle was actually charging.
                val stateByte8 = value[8].toInt() and 0xFF
                val candidate = value[9].toInt() and 0xFF
                log("AA05 状态字段：偏移8=" + "%02X".format(stateByte8) + "，偏移9=" + "%02X".format(candidate))
                updateChargeState(candidate)
                statusQueryPending = false
                handler.removeCallbacks(statusQueryTimeout)
                if (autoStartEnabled) {
                    when (candidate) {
                        0x00 -> {
                            sawUnpluggedSinceArm = true
                            pluggedStableCount = 0
                            if (!busy && !autoStartPending) autoStartedThisSession = false
                            log("自动监测：确认未插枪，已布防；等待插枪")
                        }
                        0x01 -> {
                            if (!sawUnpluggedSinceArm) {
                                log("自动监测：当前已插枪，但未观察到本轮 00 未插枪基线；为防止误启动，暂不启动")
                            } else if (!autoStartedThisSession) {
                                pluggedStableCount++
                                log("自动监测：插枪稳定计数 " + pluggedStableCount + "/2")
                                if (pluggedStableCount >= 2) {
                                    autoStartPending = true
                                    log("自动监测：检测到 00→01 且连续两次确认插枪，准备执行一次启动流程")
                                    handler.removeCallbacks(autoStartRunnable)
                                    handler.postDelayed(autoStartRunnable, 500)
                                }
                            }
                        }
                        else -> {
                            pluggedStableCount = 0
                            log("自动监测：状态值不是 00/01，保持安全等待")
                        }
                    }
                    scheduleAutoPoll(5000)
                }
            }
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

    private fun updateChargeState(stateCode: Int) {
        val display = when (stateCode) {
            0x00 -> "充电状态：未插枪"
            0x01 -> "充电状态：已插枪，尚未确认充电"
            0x02 -> "充电状态：充电中（本设备实测对应值）"
            else -> "充电状态：未知状态 0x%02X".format(stateCode)
        }
        runOnUiThread { chargeStateView.text = display }
        log(display)
    }

    // Captured wire format: FF FF 00 <payload length> <payload> <(length+payload sum) mod 256> 16
    private fun frame(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty() && payload.size <= 255)
        val length = payload.size
        val checksum = (length + payload.sumOf { it.toInt() and 0xFF }) and 0xFF
        return byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x00, length.toByte()) + payload + byteArrayOf(checksum.toByte(), 0x16)
    }

    private fun ascii(s: String) = s.toByteArray(Charset.forName("US-ASCII"))

    private fun readStatusCharacteristics() {
        val g = gatt
        if (g == null || !ready) { log("请先连接充电桩并成功订阅 FE62"); return }
        if (readInProgress) { log("状态读取正在进行"); return }
        pendingReadQueue.clear()
        listOf("FE63", "FE64").forEach { short ->
            val c = monitorCharacteristics[short]
            if (c != null && c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) pendingReadQueue.addLast(c)
            else log("$short 不支持 READ 或未发现；跳过")
        }
        if (pendingReadQueue.isEmpty()) { log("FE63/FE64 没有可主动读取的特征；请观察通知"); return }
        readInProgress = true; log("开始读取 FE63/FE64 可读状态特征"); readNextCharacteristic(g)
    }

    // Diagnostic-only path: send the captured 55 01 initialization frame, wait for AA01,
    // then issue the existing one-shot 55 05 query. It deliberately never sends 55 07.
    private fun startHandshakeStatusQuery() {
        if (!ready || busy || diagnosticHandshakePending || statusQueryPending || gatt == null || tx == null) {
            log("请先连接并订阅 FE62；当前有其他 BLE 流程进行中")
            return
        }
        val pin = pinInput.text.toString().trim()
        val serial = serialInput.text.toString().trim()
        if (pin.length != 4 || !pin.all { it.isDigit() }) { log("初始化握手需要填写 4 位数字口令"); return }
        if (serial.isEmpty() || !serial.all { it.isDigit() }) { log("设备编号格式不正确"); return }
        val now = java.util.Calendar.getInstance()
        val year = now.get(java.util.Calendar.YEAR)
        val datetime = byteArrayOf((year shr 8).toByte(), year.toByte(),
            (now.get(java.util.Calendar.MONTH) + 1).toByte(), now.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            now.get(java.util.Calendar.HOUR_OF_DAY).toByte(), now.get(java.util.Calendar.MINUTE).toByte(), now.get(java.util.Calendar.SECOND).toByte())
        val bytes = frame(byteArrayOf(0x55, 0x01) + ascii(pin) + ascii(serial) + datetime)
        val characteristic = tx ?: return
        val g = gatt ?: return
        diagnosticHandshakePending = true
        diagnosticHandshakeWriteDone = false
        diagnosticHandshakeAckReceived = false
        log("发送 55 01 初始化握手（口令和设备编号已隐藏；只查询，不启动）")
        val result = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            run { characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; characteristic.value = bytes; if (g.writeCharacteristic(characteristic)) BluetoothStatusCodes.SUCCESS else BluetoothStatusCodes.ERROR_UNKNOWN }
        }
        if (result != BluetoothStatusCodes.SUCCESS) {
            diagnosticHandshakePending = false
            log("55 01 初始化握手写入未提交：" + result)
        } else {
            handler.removeCallbacks(diagnosticHandshakeTimeout)
            handler.postDelayed(diagnosticHandshakeTimeout, 5000)
        }
    }

    private fun finishDiagnosticHandshakeIfReady() {
        if (!diagnosticHandshakePending || !diagnosticHandshakeWriteDone || !diagnosticHandshakeAckReceived) return
        diagnosticHandshakePending = false
        handler.removeCallbacks(diagnosticHandshakeTimeout)
        log("55 01 / AA01 握手完成；准备发送单次 55 05 状态查询，不执行启动命令")
        handler.postDelayed({ sendStatusQuery() }, 300)
    }

    // One-shot status poll observed in the official app capture; does not start charging.
    private fun sendStatusQuery() {
        if (!ready || busy || statusQueryPending || gatt == null || tx == null) {
            log("请先连接并订阅 FE62；启动流程执行时不能查询")
            return
        }
        val pin = pinInput.text.toString().trim()
        val serial = serialInput.text.toString().trim()
        if (pin.length != 4 || !pin.all { it.isDigit() }) { log("状态查询需要填写 4 位数字口令"); return }
        if (serial.isEmpty() || !serial.all { it.isDigit() }) { log("设备编号格式不正确"); return }
        val now = java.util.Calendar.getInstance()
        val year = now.get(java.util.Calendar.YEAR)
        val datetime = byteArrayOf((year shr 8).toByte(), year.toByte(),
            (now.get(java.util.Calendar.MONTH) + 1).toByte(), now.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            now.get(java.util.Calendar.HOUR_OF_DAY).toByte(), now.get(java.util.Calendar.MINUTE).toByte(), now.get(java.util.Calendar.SECOND).toByte())
        val bytes = frame(byteArrayOf(0x55, 0x05) + ascii(pin) + ascii(serial) + datetime)
        val characteristic = tx ?: return
        val g = gatt ?: return
        statusQueryPending = true
        log("发送 55 05 状态查询（口令和设备编号已隐藏；不执行启动命令）")
        val result = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            run { characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; characteristic.value = bytes; if (g.writeCharacteristic(characteristic)) BluetoothStatusCodes.SUCCESS else BluetoothStatusCodes.ERROR_UNKNOWN }
        }
        if (result != BluetoothStatusCodes.SUCCESS) {
            statusQueryPending = false
            log("状态查询写入未提交：" + result)
        } else {
            handler.removeCallbacks(statusQueryTimeout)
            handler.postDelayed(statusQueryTimeout, 5000)
        }
    }

    private fun startChargingSequence(automatic: Boolean = false) {
        if (!ready || busy || gatt == null || tx == null) {
            if (automatic) log("自动启动取消：蓝牙未就绪或已有流程执行")
            return
        }
        if (automatic && (!autoStartEnabled || !autoStartedThisSession)) {
            log("自动启动取消：自动开关已关闭或本次插枪会话无效")
            return
        }
        autoStartPending = false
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
        busy = true
        if (!automatic) autoStartedThisSession = true
        startButton.isEnabled = false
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
        log("发送第 ${sequenceIndex + 1}/${sequence.size} 帧（55 ${"%02X".format(command)}，等待 AA ${"%02X".format(expectedAck)}；数据字段已隐藏）")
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
            log("五帧命令均收到对应 FE62 应答。AA 07 00 仅代表桩端确认命令；仍需观察车辆实际充电状态。")
            if (autoStartEnabled) scheduleAutoPoll(5000)
        } else handler.postDelayed({ sendNextFrame() }, 250)
    }

    private fun failSequence(reason: String) {
        handler.removeCallbacks(ackTimeout)
        busy = false
        autoStartPending = false
        // Keep this session latched after any start attempt, including AA07 errors/timeouts.
        // Only a fresh, confirmed unplugged state after the sequence may re-arm auto-start.
        if (autoStartEnabled) scheduleAutoPoll(5000)
        runOnUiThread { startButton.isEnabled = ready }
        log("启动流程中止：$reason")
    }

    private fun ByteArray.toHexString(): String = joinToString(" ") { "%02X".format(it) }

    override fun onDestroy() {
        stopScan(); handler.removeCallbacksAndMessages(null); diagnosticHandshakePending = false; gatt?.disconnect(); gatt?.close(); gatt = null
        super.onDestroy()
    }
}