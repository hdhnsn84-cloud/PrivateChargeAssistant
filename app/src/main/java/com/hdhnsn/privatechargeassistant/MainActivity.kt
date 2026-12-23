package com.hdhnsn.privatechargeassistant

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.LocationManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.util.UUID

private data class ScanItem(
    val device: BluetoothDevice,
    val name: String,
    val address: String,
    val rssi: Int,
    val serviceUuids: String
)

private val BAIC_SERVICE = UUID.fromString("0000fe60-0000-1000-8000-00805f9b34fb")
private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AssistantScreen() }
    }
}

@Composable
fun AssistantScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val manager = remember { context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager }
    val adapter = remember { manager.adapter }
    val devices = remember { mutableStateListOf<ScanItem>() }
    val logs = remember { mutableStateListOf<String>() }
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("尚未扫描") }
    var connectedDevice by remember { mutableStateOf("未连接") }
    var services by remember { mutableStateOf(listOf<String>()) }
    var characteristics by remember { mutableStateOf<Map<String, BluetoothGattCharacteristic>>(emptyMap()) }
    var gatt by remember { mutableStateOf<BluetoothGatt?>(null) }
    val handler = remember { Handler(Looper.getMainLooper()) }

    fun log(message: String) {
        handler.post {
            logs.add(0, message)
            while (logs.size > 80) logs.removeAt(logs.lastIndex)
        }
    }

    // Match the known-working MG-Pile scanner: check both BLE and location permission.
    fun hasScanPermission(): Boolean {
        val locationGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val bleGranted = Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        return locationGranted && bleGranted
    }

    fun isLocationServiceEnabled(): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return try {
            if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
            else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { false }
    }

    fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        status = if (result.values.all { it }) "权限已授予，请点击扫描" else "未获得蓝牙权限：请在系统设置中允许“附近的设备”"
    }

    fun requestPermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        permissionLauncher.launch(permissions)
    }

    fun addOrUpdateResult(result: ScanResult) {
        val device = result.device
        val address = try { device.address } catch (_: SecurityException) { "地址权限不足" }
        val advertisedName = result.scanRecord?.deviceName
        val systemName = try { device.name } catch (_: SecurityException) { null }
        val name = advertisedName?.takeIf { it.isNotBlank() } ?: systemName?.takeIf { it.isNotBlank() } ?: "未命名 BLE 设备"
        val uuids = result.scanRecord?.serviceUuids?.joinToString { it.uuid.toString() } ?: "广播未公布服务 UUID"
        val item = ScanItem(device, name, address, result.rssi, uuids)
        val index = devices.indexOfFirst { it.address == address }
        if (index >= 0) devices[index] = item else devices.add(item)
    }

    val scanCallback = remember {
        object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = addOrUpdateResult(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach { addOrUpdateResult(it) } }
            override fun onScanFailed(errorCode: Int) { scanning = false; status = "扫描失败，系统错误码：$errorCode" }
        }
    }

    val gattCallback = remember {
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(bluetoothGatt: BluetoothGatt, statusCode: Int, newState: Int) {
                handler.post {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        status = "蓝牙已连接，正在读取服务"
                        connectedDevice = try { bluetoothGatt.device.name ?: bluetoothGatt.device.address } catch (_: SecurityException) { "已连接设备" }
                        try { bluetoothGatt.discoverServices() } catch (_: SecurityException) { status = "缺少蓝牙连接权限" }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        status = "蓝牙已断开（状态码：$statusCode）"
                        connectedDevice = "未连接"
                        services = emptyList()
                        characteristics = emptyMap()
                    }
                }
            }

            override fun onServicesDiscovered(bluetoothGatt: BluetoothGatt, statusCode: Int) {
                handler.post {
                    if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                        val found = mutableMapOf<String, BluetoothGattCharacteristic>()
                        val lines = mutableListOf<String>()
                        bluetoothGatt.services.forEach { service ->
                            lines.add("服务：${service.uuid}")
                            service.characteristics.forEach { characteristic ->
                                val short = characteristic.uuid.toString().substring(4, 8).uppercase()
                                found[short] = characteristic
                                lines.add("特征：$short · 属性：${propertiesText(characteristic.properties)}")
                            }
                        }
                        characteristics = found
                        services = lines
                        status = if (bluetoothGatt.getService(BAIC_SERVICE) != null) "已识别北汽 FE60 服务" else "服务读取完成，未发现 FE60"
                        log("GATT 服务发现完成；特征值：${found.keys.sorted().joinToString()}")
                    } else status = "读取服务失败，状态码：$statusCode"
                }
            }

            override fun onCharacteristicChanged(bluetoothGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                val value = characteristic.value ?: byteArrayOf()
                log("通知 ${characteristic.uuid}: ${value.toHex()}")
            }

            override fun onCharacteristicRead(bluetoothGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, statusCode: Int) {
                log("读取 ${characteristic.uuid}（状态 $statusCode）：${value.toHex()}")
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(bluetoothGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, statusCode: Int) {
                log("读取 ${characteristic.uuid}（状态 $statusCode）：${(characteristic.value ?: byteArrayOf()).toHex()}")
            }

            override fun onDescriptorWrite(bluetoothGatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, statusCode: Int) {
                log("通知订阅 ${descriptor.characteristic.uuid}：${if (statusCode == BluetoothGatt.GATT_SUCCESS) "成功" else "失败 $statusCode"}")
            }
        }
    }

    fun stopScan() {
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: SecurityException) { }
        scanning = false
    }

    fun startScan() {
        if (!hasScanPermission() || !hasConnectPermission()) { requestPermissions(); return }
        if (!isLocationServiceEnabled()) { status = "请打开手机系统定位/GPS开关后再扫描"; return }
        if (adapter == null || !adapter.isEnabled) { status = "请先打开手机蓝牙"; return }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) { status = "手机 BLE 扫描器不可用"; return }
        devices.clear()
        services = emptyList()
        characteristics = emptyMap()
        status = "正在扫描附近所有 BLE 设备（30 秒），不限制 MAC 地址"
        scanning = true
        try {
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES).setReportDelay(0L).build()
            // 不使用固定 MAC 过滤：设备可能使用随机广播地址。
            scanner.startScan(null, settings, scanCallback)
            handler.postDelayed({ if (scanning) { stopScan(); status = "扫描结束，发现 ${devices.size} 个设备" } }, 30000)
        } catch (_: SecurityException) { scanning = false; status = "蓝牙权限不足" }
        catch (e: Exception) { scanning = false; status = "启动扫描失败：${e.message ?: "未知错误"}" }
    }

    fun connect(device: BluetoothDevice) {
        stopScan()
        if (!hasConnectPermission()) { requestPermissions(); return }
        try {
            gatt?.close()
            services = emptyList()
            characteristics = emptyMap()
            connectedDevice = "正在连接"
            status = "正在建立 BLE GATT 连接"
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) { status = "缺少蓝牙连接权限" }
        catch (e: Exception) { status = "连接失败：${e.message ?: "未知错误"}" }
    }

    fun enableNotify(shortUuid: String) {
        val connection = gatt ?: run { status = "请先连接充电桩"; return }
        val characteristic = characteristics[shortUuid] ?: run { status = "未找到 FE$shortUuid"; return }
        if (!hasConnectPermission()) { requestPermissions(); return }
        try {
            if (!connection.setCharacteristicNotification(characteristic, true)) { status = "本地通知订阅失败：$shortUuid"; return }
            val descriptor = characteristic.getDescriptor(CCCD_UUID)
            if (descriptor == null) { status = "$shortUuid 没有 CCCD 描述符"; return }
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            val accepted = connection.writeDescriptor(descriptor)
            status = if (accepted) "正在订阅 FE$shortUuid 通知" else "提交通知订阅失败：FE$shortUuid"
        } catch (_: SecurityException) { status = "缺少蓝牙连接权限" }
    }

    fun readValue(shortUuid: String) {
        val connection = gatt ?: run { status = "请先连接充电桩"; return }
        val characteristic = characteristics[shortUuid] ?: run { status = "未找到 FE$shortUuid"; return }
        if (!hasConnectPermission()) { requestPermissions(); return }
        try {
            status = if (connection.readCharacteristic(characteristic)) "正在读取 FE$shortUuid" else "读取请求未能提交：FE$shortUuid"
        } catch (_: SecurityException) { status = "缺少蓝牙连接权限" }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopScan()
            try { gatt?.disconnect(); gatt?.close() } catch (_: SecurityException) { }
        }
    }

    MaterialTheme {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("私桩自动充电助手", style = MaterialTheme.typography.headlineSmall)
            Text("北汽 BJA12B3 · 全量扫描修正版 0.5.1")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("检测状态", style = MaterialTheme.typography.titleMedium)
                    Text(status)
                    Text("连接设备：$connectedDevice")
                    Text("扫描模式：附近设备全量扫描；留意 BAIC-XD2603300270", style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { startScan() }, enabled = !scanning, modifier = Modifier.weight(1f)) { Text(if (scanning) "扫描中…" else "扫描北汽充电桩") }
                OutlinedButton(onClick = { stopScan(); try { gatt?.disconnect() } catch (_: SecurityException) { }; status = "已请求断开连接" }) { Text("断开") }
            }
            Text("发现的设备（点击连接）", style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.weight(0.7f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                items(devices, key = { it.address }) { item ->
                    Card(onClick = { connect(item.device) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp)) {
                            Text(item.name, style = MaterialTheme.typography.titleSmall)
                            Text(item.address + " · ${item.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Text("北汽 FE60 特征值操作（仅读取/订阅，不发送控制命令）", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { enableNotify("FE62") }, modifier = Modifier.weight(1f)) { Text("订阅 FE62") }
                OutlinedButton(onClick = { enableNotify("FE63") }, modifier = Modifier.weight(1f)) { Text("订阅 FE63") }
                OutlinedButton(onClick = { enableNotify("FE64") }, modifier = Modifier.weight(1f)) { Text("订阅 FE64") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { readValue("FE63") }, modifier = Modifier.weight(1f)) { Text("读取 FE63") }
                OutlinedButton(onClick = { readValue("FE64") }, modifier = Modifier.weight(1f)) { Text("读取 FE64") }
            }
            Text("GATT 服务与特征值", style = MaterialTheme.typography.titleSmall)
            LazyColumn(Modifier.weight(0.8f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(services) { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            Text("通信日志", style = MaterialTheme.typography.titleSmall)
            LazyColumn(Modifier.weight(0.8f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(logs) { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            Text("本版本只读取和订阅，不会启动、停止或修改充电桩设置。", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun propertiesText(properties: Int): String {
    val labels = mutableListOf<String>()
    if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) labels.add("READ")
    if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) labels.add("WRITE")
    if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) labels.add("WRITE_NO_RESPONSE")
    if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) labels.add("NOTIFY")
    if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) labels.add("INDICATE")
    return labels.joinToString().ifBlank { "未知" }
}

private fun ByteArray.toHex(): String = if (isEmpty()) "(空)" else joinToString(" ") { "%02X".format(it) }
