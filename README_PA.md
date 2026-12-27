# Mobilerun Portal — PA Edition (`0.7.28-pa5`)

基于上游 [`droidrun/mobilerun-portal`](https://github.com/droidrun/mobilerun-portal)（`v0.7.28`）扩展的单 APK 版本，面向 **免电脑本地后台虚拟屏自动化** 与 **可选免蓝牙静音通话音频桥接** 场景。

> English TL;DR: Single-APK patched Mobilerun Portal adding zero-PC on-device `uid 2000` bootstrap (standard Wireless Debugging, no GMS/ML Kit), a local `scrcpy-server 5.0.1` background virtual display HTTP API, gzip `/pa/live-state`, and an optional (off-by-default) zero-Bluetooth silent call audio bridge.

---

## 1. 相比上游 `v0.7.28` 的核心增强

1. **免电脑 `uid 2000` 自举（Zero-PC Shell Bootstrap）**
   - 单 APK 内置基于 Android 11+ 标准 **无线调试（Wireless Debugging）** 的配对与自举链路（纯开源 `libadb-android` + `conscrypt` + `bcpkix`，**无 GMS / 无 ML Kit 依赖**）。
   - 主界面与设置页新增 **「PA 免电脑虚拟屏底座（Shell Access）」** 卡片，无需连接电脑 USB 或额外安装 Shizuku。
   - 内置 **小米 / HyperOS 通知栏展开提示**，并提供 **「手动配对（端口 + 6 位码）」** 兜底入口。
2. **手机本地后台虚拟屏（On-Device Virtual Display）**
   - 在 `uid 2000` 进程内直接托管经 SHA-256 校验的 `scrcpy-server 5.0.1`，通过本地 HTTP 服务（默认端口 `8080`，严格单头 `Authorization: Bearer <AUTH_TOKEN>` 鉴权）统一暴露 `/pa/shell/*` 与 `/pa/virtual-display/*` 接口。
   - 建屏后自动将 Portal 的无障碍读取与输入目标绑定到该虚拟屏（`targetDisplayId`），不打扰主屏正常使用；回收时自动解绑。
3. **`pa4` 低延迟状态快轨（`/pa/live-state`）**
   - 新增 `GET /pa/live-state?display=<id>`：按指定 `displayId` 批量遍历无障碍树，直取最新页面与设备状态并以 `gzip` 压缩返回。
4. **可选的免蓝牙静音通话音频桥接（默认关闭，不影响虚拟屏）**
   - 仅当用户在 App 内主动点击 **「申请设为默认电话应用（`ROLE_DIALER`）」** 后才会启用；**未开启时对虚拟屏与无障碍完全无影响**。
   - 开启后通过 `uid 2000` 音频引擎（`VOICE_DOWNLINK` 下行采集 + `AudioDeviceInfo.TYPE_TELEPHONY` 上行注入）及 `/pa/call/*` HTTP + `/pa/call/ws` RFC 6455 WebSocket（双向 16 kHz / 16-bit LE mono PCM，20 ms = 640 bytes/frame）提供免蓝牙静默双向通话控制与音频流桥接。

---

## 2. 首次安装注意事项

> [!IMPORTANT]
> 本发行包为 **Debug 签名 APK**（包名仍为 `com.mobilerun.portal`），与上游官方 Release APK 使用不同的签名密钥。
> **如果手机里之前安装过原版 Mobilerun Portal，请务必先彻底卸载原版，再安装 `com.mobilerun.portal-0.7.28-pa5-debug.apk`**，否则 Android 系统会因签名不一致拒绝覆盖安装。

---

## 3. 3 分钟快速上手

### 第 1 步：安装与开启基础服务
1. 如有原版 Mobilerun Portal，先卸载；然后安装 `com.mobilerun.portal-0.7.28-pa5-debug.apk`。
2. 打开 **Mobilerun Portal**：
   - 开启 **无障碍服务（Accessibility Service）**；
   - 确认本地 HTTP Socket 服务处于运行状态（默认监听 `8080` 端口）；
   - 复制主界面显示的 **Auth Token**（后续所有 `/pa/*` 请求均使用 `Authorization: Bearer <TOKEN>`）；
   - 建议在 App **Settings → Permissions** 中开启 **Unrestricted Battery（电池无限制）**，防止国产 ROM 在后台回收本地服务。

### 第 2 步：完成一次无线调试 6 位码配对（仅需一次）
1. 确保手机已连接 Wi-Fi，且系统已开启「开发者选项」。
2. 在 Portal 主界面找到 **「PA 免电脑虚拟屏底座（Shell Access）」** 卡片，点击 **「无线调试配对」**（App 会启动配对通知并跳转到系统开发者选项）。
3. 进入系统 **开发者选项 → 无线调试**，打开开关，点击 **「使用配对码配对设备」**，记下弹窗中的 **端口** 和 **6 位配对码**：
   - **快捷方式**：下拉通知栏，在配对通知中直接输入 6 位码提交；
   - **小米 / HyperOS 或收不到通知输入框时的兜底**：双指下拉该通知展开按钮，或直接切回 Portal，点击 **「手动配对（端口 + 6 位码）」**，填入刚才的端口和 6 位码，点击 **「执行手动配对并启动」**。
4. 配对完成后，卡片状态变为 **「状态：运行中 · uid 2000」**。后续手机重启或服务退出后，无需重新配对，只要连着 Wi-Fi 点「启动/刷新」（或调 `POST /pa/shell/ensure`）即可重新拉起。

### 第 3 步：调用 HTTP API 创建、操作并回收虚拟屏

假设手机局域网 IP 为 `<PHONE_IP>`（如通过本机 `adb forward tcp:8080 tcp:8080` 则用 `127.0.0.1`），Auth Token 为 `<TOKEN>`：

```bash
export BASE="http://<PHONE_IP>:8080"
export TOKEN="<YOUR_AUTH_TOKEN>"

# 1) 检查 uid 2000 底座状态（若未启动可改调 POST /pa/shell/ensure）
curl -sS -H "Authorization: Bearer $TOKEN" "$BASE/pa/shell/status"

# 2) 创建后台虚拟屏（默认 610x1356 @ 240 dpi，返回 displayId 并自动绑定无障碍目标屏）
curl -sS -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"width":610,"height":1356,"dpi":240}' \
  "$BASE/pa/virtual-display/open"

# 3) 在虚拟屏启动目标 App，并拉取虚拟屏 PNG 截图（响应头附带 X-PA-Display-Id）
curl -sS -X POST -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"packageName":"com.android.settings"}' \
  "$BASE/pa/virtual-display/launch"

curl -sS -H "Authorization: Bearer $TOKEN" \
  "$BASE/pa/virtual-display/screenshot" -o vd.png

# 4)（可选）gzip 快轨读取指定虚拟屏实时无障碍树 + 设备状态（将 <DISPLAY_ID> 替换为第 2 步返回的 displayId）
curl -sS --compressed -H "Authorization: Bearer $TOKEN" \
  "$BASE/pa/live-state?display=<DISPLAY_ID>"

# 5) 任务结束后回收虚拟屏（自动解绑 targetDisplayId）
curl -sS -X POST -H "Authorization: Bearer $TOKEN" \
  "$BASE/pa/virtual-display/close"
```

---

## 4. PA 扩展 API 一览

所有 `/pa/*` 端点均运行在 Portal 本地 HTTP 端口（默认 `8080`），强制要求单个 `Authorization: Bearer <AUTH_TOKEN>` 请求头。

### 底座与虚拟屏（`PaShellHttpRouter`）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/pa/shell/status` | 查询配对状态、`uid 2000` 运行状态、能力列表与虚拟屏摘要 |
| `POST` | `/pa/shell/ensure` | 幂等拉起 `uid 2000` 底座（未配对返回 `409`，未连 Wi-Fi 返回 `503`） |
| `POST` | `/pa/virtual-display/open` | 创建虚拟屏（可选 JSON：`width`, `height`, `dpi`, `maxSize`）并自动绑定 `targetDisplayId` |
| `GET` | `/pa/virtual-display/status` | 查询当前虚拟屏是否活跃及 `displayId` / `surfaceId` / 分辨率 |
| `POST` | `/pa/virtual-display/launch` | 在当前虚拟屏启动指定包名：`{"packageName":"..."}` |
| `POST` | `/pa/virtual-display/input` | 虚拟屏注入输入：`tap` (`x,y`) / `swipe` (`x1,y1,x2,y2,durationMs`) / `keyevent` (`keyCode`) |
| `GET` | `/pa/virtual-display/screenshot` | 截取当前虚拟屏，返回 `image/png`（附带 `X-PA-Display-Id` 响应头） |
| `POST` | `/pa/virtual-display/handover` | 将虚拟屏中指定 `packageName` 的任务移回主屏显示 |
| `POST` | `/pa/virtual-display/close` | 销毁当前虚拟屏并解绑 `targetDisplayId` |
| `GET` | `/pa/live-state?display=<id>` | 指定 `displayId` 的最新无障碍树 + 状态（`gzip` 压缩） |

### 可选静音通话桥接（`PaCallHttpRouter` + `PaCallWebSocketSession`，需开启默认电话应用）

| Method | Path | 说明 |
| --- | --- | --- |
| `GET` | `/pa/call/status` | 查询 `ROLE_DIALER` 状态、当前通话快照与 `callAudioReady` |
| `POST` | `/pa/call/place` | 发起呼出：`{"to":"+86...","silent":true}` |
| `POST` | `/pa/call/answer` | 接听来电（可选 `callId`、`silent`） |
| `POST` | `/pa/call/hangup` | 挂断通话并停止音频桥接 |
| `POST` | `/pa/call/reject` | 拒接来电 |
| `POST` | `/pa/call/hold` / `/pa/call/unhold` | 保持 / 恢复通话 |
| `POST` | `/pa/call/dtmf` | 发送双音多频按键：`{"digits":"123#"}` |
| `GET` (WS) | `/pa/call/ws` | RFC 6455 WebSocket：文本帧传 JSON 信令（`hello`, `call.state`, `call.place`, `call.answer`, `call.hangup`, `call.dtmf`, `audio.clear`, `ping`/`pong`），二进制帧传双向 `16 kHz / 16-bit LE mono PCM`（20 ms = 640 bytes/frame） |

---

## 5. 跨机型兼容性说明（实话实说）

- **本地虚拟屏（推荐主力能力）**：
  - 依赖 Android 11+ 标准无线调试与 `scrcpy-server` 虚拟屏机制，主流 Android 11–16 机型大概率可用。
  - 各家国产 ROM（HyperOS / ColorOS / OriginOS / MagicOS 等）对后台进程存活、电池优化及通知样式限制不一，建议开启 **电池无限制 / 允许后台运行**，遇到通知栏无法直接填配对码时直接使用 App 内「手动配对」入口。
- **免蓝牙静音通话音频桥接（实验性 / 可选）**：
  - 依赖厂商底层 Audio HAL 对 `uid 2000` 下 `VOICE_DOWNLINK` 采集与 `AudioDeviceInfo.TYPE_TELEPHONY` 上行注入的支持。
  - 目前已实测机型为 **Redmi Note 14 Pro+（Android 16 / HyperOS）**，以及参考架构项目验证过的 **vivo V40**；**其他品牌与机型尚未经过实测，需真机实测确认**。
  - 该能力默认关闭，不申请默认电话应用即完全不介入通话，不影响虚拟屏与无障碍功能。

---

## 6. 从源码构建与测试

需要 JDK 17 与 Android SDK（`compileSdk = 34`）：

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug -PversionName=0.7.28-pa5 -PversionCode=559
# 产物位置：app/build/outputs/apk/debug/com.mobilerun.portal-0.7.28-pa5-debug.apk
```

---

## 7. 开源协议与致谢（License & Attributions）

- **上游项目**：本仓库基于 [`droidrun/mobilerun-portal`](https://github.com/droidrun/mobilerun-portal)（`v0.7.28`），完整保留并遵循其 **GNU Affero General Public License v3.0 (AGPL-3.0)** 开源协议，详见根目录 [`LICENSE`](LICENSE)。
- **`scrcpy-server 5.0.1`**：内置于 `app/src/main/assets/pa/scrcpy-server`（版本与校验见 `app/src/main/assets/pa/scrcpy-version.txt`），来自 [`Genymobile/scrcpy`](https://github.com/Genymobile/scrcpy)，遵循 **Apache License 2.0**。
- **通话音频架构参考**：可选免蓝牙静音通话音频桥接（`VOICE_DOWNLINK` / `TYPE_TELEPHONY`）的思路参考自 [`Manohar-k-Reddy/openline`](https://github.com/Manohar-k-Reddy/openline)，遵循 **MIT License**。
- **其他新增开源依赖**：[`MuntashirAkon/libadb-android`](https://github.com/MuntashirAkon/libadb-android)、`org.conscrypt:conscrypt-android`、`org.lsposed.hiddenapibypass`、`org.bouncycastle:bcpkix-jdk15to18`。
