# PrivateChargeAssistant

北汽私桩助手独立 Android BLE 实验工程。

## Android 工程
源码位于 [android/](android/)。

当前版本只实现 BLE 扫描、GATT 连接、FE60 服务识别和 FE62 通知监听。尚未开放充电启动/停止控制，因为认证流程、校验规则及完整状态机仍需验证。

使用 Android Studio 打开 `android` 目录，安装 Android SDK 35 和 JDK 17 后构建。
