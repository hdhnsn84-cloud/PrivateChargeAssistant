package com.hdhnsn.privatechargeassistant

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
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

private data class ScanItem(
    val device: BluetoothDevice,
    val name: String,
    val address: String,
    val rssi: Int,
    val serviceUuids: String
)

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
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("尚未扫描") }
    var connectedDevice by remember { mutableStateOf("未连接") }
    var services by remember { mutableStateOf(listOf<String>()) }
    var gatt by remember { mutableStateOf<BluetoothGatt?>(null) }
    val handler = remember { Handler(Looper.getMainLooper()) }

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        else ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) status = "权限已授予，请点击扫描"
        else status = "未获得蓝牙权限：请在系统设置中允许“附近的设备”"
    }

    fun requestPermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        permissionLauncher.launch(permissions)
    }

    fun addOrUpdateResult(result: ScanResult) {
        val device = result.device
        val address = try { device.address } catch (_: SecurityException) { "地址权限不足" }
        val advertisedName = result.scanRecord?.deviceName
        val systemName = try { device.name } catch (_: SecurityException) { null }
        val name = advertisedName?.takeIf { it.isNotBlank() }
            ?: systemName?.takeIf { it.isNotBlank() }
            ?: "未命名 BLE 设备"
        val uuids = result.scanRecord?.serviceUuids?.joinToString { it.uuid.toString() } ?: "广播未公布服务 UUID"
        val item = ScanItem(device, name, address, result.rssi, uuids)
        val index = devices.indexOfFirst { it.address == address }
        if (index >= 0) devices[index] = item else devices.add(item)
    }

    val scanCallback = remember {
        object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                addOrUpdateResult(result)
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { addOrUpdateResult(it) }
            }
            override fun onScanFailed(errorCode: Int) {
                scanning = false
                status = "扫描失败，系统错误码：$errorCode"
            }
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
                    }
                }
            }
            override fun onServicesDiscovered(bluetoothGatt: BluetoothGatt, statusCode: Int) {
                handler.post {
                    if (statusCode == BluetoothGatt.GATT_SUCCESS) {
                        services = bluetoothGatt.services.flatMap { service ->
                            listOf("服务：${service.uuid}") + service.characteristics.map { characteristic ->
                                "特征：${characteristic.uuid}（属性：${characteristic.properties}）"
                            }
                        }
                        status = "服务读取完成，共 ${bluetoothGatt.services.size} 个服务"
                    } else status = "读取服务失败，状态码：$statusCode"
                }
            }
        }
    }

    fun stopScan() {
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: SecurityException) { }
        scanning = false
    }

    fun startScan() {
        if (!hasScanPermission() || !hasConnectPermission()) { requestPermissions(); return }
        if (adapter == null || !adapter.isEnabled) { status = "请先打开手机蓝牙"; return }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) { status = "手机 BLE 扫描器不可用，请确认系统蓝牙已开启"; return }
        devices.clear()
        services = emptyList()
        status = "正在按已确认的北汽桩 MAC 定向扫描（30 秒）"
        scanning = true
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setReportDelay(0L)
                .build()
            val targetFilter = ScanFilter.Builder()
                .setDeviceAddress("EC:30:8E:89:5E:0C")
                .build()
            scanner.startScan(listOf(targetFilter), settings, scanCallback)
            handler.postDelayed({
                if (scanning) {
                    stopScan()
                    status = "扫描结束，发现 ${devices.size} 个 BLE 设备"
                }
            }, 30000)
        } catch (_: SecurityException) {
            scanning = false
            status = "蓝牙权限不足，请允许附近设备权限后重试"
        } catch (e: Exception) {
            scanning = false
            status = "启动扫描失败：${e.message ?: "未知错误"}"
        }
    }

    fun connect(device: BluetoothDevice) {
        stopScan()
        if (!hasConnectPermission()) { requestPermissions(); return }
        try {
            gatt?.close()
            services = emptyList()
            connectedDevice = "正在连接"
            status = "正在建立 BLE GATT 连接"
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) {
            status = "缺少蓝牙连接权限"
        } catch (e: Exception) {
            status = "连接失败：${e.message ?: "未知错误"}"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopScan()
            try { gatt?.disconnect(); gatt?.close() } catch (_: SecurityException) { }
        }
    }

    MaterialTheme {
        Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("私桩自动充电助手", style = MaterialTheme.typography.headlineSmall)
            Text("BJA12B3 · 北汽定向扫描测试版 0.4.0")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("检测状态", style = MaterialTheme.typography.titleMedium)
                    Text(status)
                    Text("当前连接：$connectedDevice")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { startScan() }, enabled = !scanning, modifier = Modifier.weight(1f)) {
                    Text(if (scanning) "扫描中…" else "重新扫描")
                }
                OutlinedButton(onClick = { stopScan(); try { gatt?.disconnect() } catch (_: SecurityException) { }; status = "已请求断开连接" }) {
                    Text("断开")
                }
            }
            Text("目标 MAC：EC:30:8E:89:5E:0C · 预期 GATT 服务：FFF0", style = MaterialTheme.typography.bodySmall)
            Text("发现的 BLE 设备（点击设备进行连接）", style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(devices, key = { it.address }) { item ->
                    Card(onClick = { connect(item.device) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(item.name, style = MaterialTheme.typography.titleSmall)
                            Text(item.address, style = MaterialTheme.typography.bodySmall)
                            Text("信号：${item.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                            Text("服务：${item.serviceUuids}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Text("本版本优先按北汽桩 MAC 定向扫描并读取 GATT；不发送充电控制命令。", style = MaterialTheme.typography.bodySmall)
        }
    }
}
