package com.hdhnsn.privatechargeassistant

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AssistantScreen() }
    }
}

@Composable
fun AssistantScreen() {
    var autoStart by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("尚未连接充电桩") }
    MaterialTheme {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text("私桩自动充电助手", style = MaterialTheme.typography.headlineSmall)
            Text("北汽家用充电桩 · 独立控制助手")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前状态", style = MaterialTheme.typography.titleMedium)
                    Text(status)
                    Text("连接协议尚未接入：此版本不会向充电桩发送启动或停止命令。", style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = autoStart, onCheckedChange = { autoStart = it })
                Spacer(Modifier.width(10.dp))
                Text(if (autoStart) "自动启动开关：已开启（演示）" else "自动启动开关：已关闭")
            }
            Button(onClick = { status = "手动启动功能待接入北汽官方控制接口" }, Modifier.fillMaxWidth()) { Text("手动启动") }
            OutlinedButton(onClick = { status = "停止功能待接入北汽官方控制接口" }, Modifier.fillMaxWidth()) { Text("停止充电") }
            Text("安全提示：在协议、身份认证和充电状态校验完成前，请继续使用原北京越野 APP 控制充电。", style = MaterialTheme.typography.bodySmall)
        }
    }
}
