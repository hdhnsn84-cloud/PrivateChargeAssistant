#include <Arduino.h>
#include <NimBLEDevice.h>
#include <Preferences.h>
#include <time.h>
#include <vector>

// ESP32-S3 BLE gateway prototype for BAIC BJA12B3.
// Safe default: never start until a fresh unplugged state (00) then two plugged (01) polls.
static const char* TARGET_NAME = "BAIC-XD2603300270";
static const char* TARGET_MAC  = "ec:30:8e:89:5e:0c";
static const NimBLEUUID SERVICE_UUID("0000fe60-0000-1000-8000-00805f9b34fb");
static const NimBLEUUID TX_UUID("0000fe61-0000-1000-8000-00805f9b34fb");
static const NimBLEUUID RX_UUID("0000fe62-0000-1000-8000-00805f9b34fb");

Preferences prefs;
String pinCode;
String serialNo = "736202603300270";
NimBLEClient* client = nullptr;
NimBLERemoteCharacteristic* txChar = nullptr;
NimBLERemoteCharacteristic* rxChar = nullptr;
volatile bool connected = false, notifyReady = false, ackAvailable = false, statusAvailable = false;
volatile uint8_t ackCommand = 0, ackResult = 0, pileState = 0xFF;
bool autoEnabled = true, armedByUnplugged = false, startLatchedForSession = false;
uint8_t pluggedStableCount = 0;
unsigned long lastPollMs = 0, lastReconnectMs = 0;

void logLine(const String& s) { Serial.println("[" + String(millis()) + " ms] " + s); }

uint8_t checksum(const uint8_t* data, size_t len) {
  uint16_t sum = len;
  for (size_t i = 0; i < len; ++i) sum += data[i];
  return (uint8_t)(sum & 0xFF);
}
std::vector<uint8_t> makeFrame(const std::vector<uint8_t>& p) {
  std::vector<uint8_t> f;
  if (p.empty() || p.size() > 255) return f;
  f = {0xFF, 0xFF, 0x00, (uint8_t)p.size()};
  f.insert(f.end(), p.begin(), p.end());
  f.push_back(checksum(p.data(), p.size())); f.push_back(0x16);
  return f;
}
void appendAscii(std::vector<uint8_t>& out, const String& s) {
  for (size_t i = 0; i < s.length(); ++i) out.push_back((uint8_t)s[i]);
}
void appendDateTime(std::vector<uint8_t>& out) {
  struct tm t;
  if (!getLocalTime(&t, 20)) { out.insert(out.end(), {0,0,0,0,0,0,0}); return; }
  int year = t.tm_year + 1900;
  out.insert(out.end(), {(uint8_t)(year >> 8), (uint8_t)year, (uint8_t)(t.tm_mon+1),
    (uint8_t)t.tm_mday, (uint8_t)t.tm_hour, (uint8_t)t.tm_min, (uint8_t)t.tm_sec});
}
std::vector<uint8_t> buildCommand(uint8_t command) {
  std::vector<uint8_t> p = {0x55, command};
  appendAscii(p, pinCode);
  if (command == 0x0D) return makeFrame(p);
  if (command == 0x07) {
    p.insert(p.end(), {0,0,0}); appendAscii(p, serialNo); p.push_back(0);
    return makeFrame(p);
  }
  appendAscii(p, serialNo); appendDateTime(p);
  return makeFrame(p);
}

void onNotify(NimBLERemoteCharacteristic*, uint8_t* data, size_t len, bool) {
  if (!data || len < 10) return;
  // Match the AA response header observed in the Android HCI/GATT logs.
  if (data[0] != 0xFF || data[1] != 0xFF || data[4] != 0xFF ||
      data[5] != 0xFF || data[6] != 0x00 || data[7] != 0xAA) return;
  ackCommand = data[8]; ackResult = data[9]; ackAvailable = true;
  if (ackCommand == 0x05 && len >= 10) {
    // APK parser uses absolute notification offset 9 as the state candidate.
    pileState = data[9]; statusAvailable = true;
  }
}
class ClientEvents : public NimBLEClientCallbacks {
  void onConnect(NimBLEClient*) override { connected = true; logLine("BLE 已连接"); }
  void onDisconnect(NimBLEClient*, int reason) override {
    connected = false; notifyReady = false; txChar = nullptr; rxChar = nullptr;
    logLine("BLE 断开，原因码 " + String(reason));
  }
} clientEvents;
class ScanEvents : public NimBLEScanCallbacks {
  void onResult(const NimBLEAdvertisedDevice* d) override {
    if (!d) return;
    String n = d->getName().c_str();
    if (d->getAddress().toString().equalsIgnoreCase(TARGET_MAC) || n == TARGET_NAME) {
      logLine("发现目标桩 " + d->getAddress().toString().c_str());
      NimBLEDevice::getScan()->stop();
    }
  }
} scanEvents;

bool connectPile() {
  NimBLEScan* scan = NimBLEDevice::getScan();
  scan->setScanCallbacks(&scanEvents, false);
  scan->setActiveScan(true); scan->setInterval(100); scan->setWindow(80);
  logLine("扫描目标充电桩...");
  scan->start(5, false);
  NimBLEScanResults results = scan->getResults();
  NimBLEAdvertisedDevice* found = nullptr;
  for (int i=0; i<results.getCount(); ++i) {
    const NimBLEAdvertisedDevice* d = results.getDevice(i);
    if (d && (d->getAddress().toString().equalsIgnoreCase(TARGET_MAC) ||
              String(d->getName().c_str()) == TARGET_NAME)) {
      found = new NimBLEAdvertisedDevice(*d); break;
    }
  }
  scan->clearResults();
  if (!found) { logLine("未发现目标桩，稍后重试"); return false; }
  if (client) { NimBLEDevice::deleteClient(client); client=nullptr; }
  client = NimBLEDevice::createClient();
  client->setClientCallbacks(&clientEvents, false);
  bool ok = client->connect(found); delete found;
  if (!ok) { logLine("连接失败"); return false; }
  NimBLERemoteService* service = client->getService(SERVICE_UUID);
  if (!service) { logLine("未发现 FE60 服务"); client->disconnect(); return false; }
  txChar = service->getCharacteristic(TX_UUID);
  rxChar = service->getCharacteristic(RX_UUID);
  if (!txChar || !rxChar || !txChar->canWrite()) {
    logLine("FE61/FE62 特征缺失或 FE61 不可写"); client->disconnect(); return false;
  }
  if (!rxChar->canNotify() || !rxChar->subscribe(true, onNotify)) {
    logLine("FE62 通知订阅失败"); client->disconnect(); return false;
  }
  notifyReady = true;
  armedByUnplugged = false; pluggedStableCount = 0; startLatchedForSession = false;
  lastPollMs = 0;
  logLine("FE60/FE61/FE62 就绪，FE62 通知已订阅");
  return true;
}

bool writeAndWait(uint8_t command, uint8_t expectedResult, bool checkResult, uint32_t timeoutMs=4500) {
  if (!connected || !notifyReady || !txChar) return false;
  std::vector<uint8_t> f = buildCommand(command);
  ackAvailable = false;
  if (!txChar->writeValue(f.data(), f.size(), true)) {
    logLine("写入命令失败 55 " + String(command, HEX)); return false;
  }
  unsigned long start = millis();
  while (millis()-start < timeoutMs) {
    if (ackAvailable && ackCommand == (uint8_t)(command == 0x01 ? 0x01 : command)) {
      uint8_t result = ackResult; ackAvailable = false;
      if (checkResult && result != expectedResult) {
        logLine("AA 应答码异常，命令 " + String(command, HEX) + " 返回 " + String(result, HEX));
        return false;
      }
      return true;
    }
    delay(10);
  }
  logLine("等待 AA 应答超时，命令 " + String(command, HEX));
  return false;
}

bool pollState() {
  statusAvailable = false;
  if (!writeAndWait(0x01, 0, false)) return false;
  delay(250);
  if (!writeAndWait(0x05, 0, false)) return false;
  unsigned long start=millis();
  while (!statusAvailable && millis()-start < 1200) delay(10);
  if (!statusAvailable) { logLine("未取得 AA05 状态字段，保持安全不启动"); return false; }
  uint8_t state = pileState;
  logLine("桩状态字段候选值：" + String(state, HEX));
  if (!autoEnabled) return true;
  if (state == 0x00) {
    armedByUnplugged=true; pluggedStableCount=0; startLatchedForSession=false;
    logLine("确认未插枪，已布防");
  } else if (state == 0x01) {
    if (!armedByUnplugged) logLine("当前已插枪但没有本轮未插枪基线，不启动");
    else if (!startLatchedForSession) {
      if (pluggedStableCount < 2) ++pluggedStableCount;
      logLine("插枪稳定确认 " + String(pluggedStableCount) + "/2");
    }
  } else {
    pluggedStableCount=0; logLine("未知状态，不触发启动");
  }
  return true;
}
bool startChargeOnce() {
  if (!autoEnabled || !armedByUnplugged || pluggedStableCount<2 || startLatchedForSession) return false;
  startLatchedForSession=true; // latch before sending to prevent duplicate starts
  logLine("开始五帧启动流程");
  const uint8_t cmds[]={0x01,0x05,0x0D,0x05,0x07};
  const uint8_t results[]={0,0,2,0,0};
  for (int i=0;i<5;++i) {
    if (!writeAndWait(cmds[i],results[i],i==2 || i==4)) {
      logLine("启动流程中止；本轮已锁定，避免重复发送"); return false;
    }
    delay(250);
  }
  logLine("五帧均收到应答；AA07 00 不是实际充电成功证明，请核对桩/车辆状态");
  return true;
}
void help() {
  Serial.println("PIN=四位数字 (保存但不回显)");
  Serial.println("SERIAL=设备编号 | AUTO=ON | AUTO=OFF | STATUS | HELP");
}
void serialCommand() {
  if (!Serial.available()) return;
  String s=Serial.readStringUntil('\n'); s.trim();
  if (s.startsWith("PIN=")) {
    String p=s.substring(4);
    if (p.length()==4 && p.toInt()>=0 && p.toInt()<=9999) {
      pinCode=p; prefs.putString("pin",pinCode); logLine("口令已保存（不回显）");
    } else logLine("口令格式错误，需要四位数字");
  } else if (s.startsWith("SERIAL=")) {
    String v=s.substring(7);
    if (v.length()>=8 && v.length()<=24 && v.toInt()>0) {
      serialNo=v; prefs.putString("serial",serialNo); logLine("设备编号已保存");
    } else logLine("设备编号格式错误");
  } else if (s=="AUTO=ON") { autoEnabled=true; prefs.putBool("auto",true); logLine("自动逻辑已开启"); }
  else if (s=="AUTO=OFF") { autoEnabled=false; prefs.putBool("auto",false); logLine("自动逻辑已关闭"); }
  else if (s=="STATUS") logLine(String("BLE=")+(connected?"连接":"断开")+
    " FE62="+(notifyReady?"已订阅":"未订阅")+" PIN="+(pinCode.length()==4?"已配置":"未配置")+
    " SERIAL="+serialNo+" AUTO="+(autoEnabled?"ON":"OFF"));
  else if (s=="HELP") help();
  else if (s.length()) logLine("未知命令，输入 HELP");
}
void setup() {
  Serial.begin(115200); delay(500);
  prefs.begin("baic-gw",false);
  pinCode=prefs.getString("pin","");
  serialNo=prefs.getString("serial",serialNo);
  autoEnabled=prefs.getBool("auto",true);
  NimBLEDevice::init("BAIC-Charge-Gateway");
  NimBLEDevice::setPower(ESP_PWR_LVL_P9);
  logLine("北汽 BJA12B3 ESP32-S3 网关启动；先配置 PIN=四位数字");
  logLine(String("目标桩：")+TARGET_NAME+" / "+TARGET_MAC);
  help();
}
void loop() {
  serialCommand();
  if (pinCode.length()!=4) { delay(50); return; }
  if (!connected) {
    if (millis()-lastReconnectMs>3000) { lastReconnectMs=millis(); connectPile(); }
    delay(20); return;
  }
  if (!notifyReady) { delay(50); return; }
  if (millis()-lastPollMs>=5000) {
    lastPollMs=millis();
    if (pollState() && armedByUnplugged && pluggedStableCount>=2 && !startLatchedForSession)
      startChargeOnce();
  }
  delay(10);
}