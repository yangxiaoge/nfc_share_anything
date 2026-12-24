# 碰传 (TapShare)

**简体中文** | [English](README_EN.md)

一款基于 **Android 原生 NFC (HCE + ReaderMode) + Wi-Fi Direct (5GHz 优先) + Socket 双工长连接** 开发的免系统签名碰一碰快传应用。打开应用即可同时作为接收方与发送方，轻触手机背部 0.2 秒完成握手建连，拿开手机即可高速双向互传文字、链接、图片、视频、任意文件及已安装应用（APK）。

> **致谢与协作说明**
> * **UI 视觉设计**：由 **ChatGPT** 设计界面原型与交互布局方案
> * **代码开发实现**：由 **Antigravity** 完成全部 Android (Kotlin + XML) 工程开发与真机联调

---

## 📱 效果预览

| 发送端（实时进度与速率） | 接收端（实时进度与保存） |
| :---: | :---: |
| <img src="docs/screenshots/sender_transferring.jpg" width="280" alt="发送端截图" /> | <img src="docs/screenshots/receiver_transferring.png" width="280" alt="接收端截图" /> |

---

## ✨ 核心特性

1. **普通签名即可运行，无需 Root / 系统签名**
   * 全链路基于 Android 标准公开 API，不依赖已被系统移除的 Android Beam。
   * 安装即具备完整 NFC 握手、Wi-Fi Direct 免弹窗直连与高速传输能力。
2. **双角色自动切换，一碰建连双向互传**
   * **默认待机即接收方**：应用处于前台（或亮屏解锁状态）时，通过 `HostApduService`（HCE）随时准备响应碰一碰。
   * **发送即切读卡器**：选好内容或点击「碰一碰连接」时自动建组并开启 `NfcAdapter.enableReaderMode`，同时通过 `ForegroundDispatch` 静默拦截分发，避免弹出第三方 NFC 选择框。
   * **建连后全双工**：P2P 链路建立后，双方无需再次碰触即可在同一会话中随时互相发送文字与文件。
3. **支持“传一切”**
   * **文字与链接**：支持输入框发送、剪贴板一键粘贴发送、自动识别 URL 并一键跳转打开。
   * **任意文件 / 图片 / 视频**：支持应用内多选文件（SAF），并注册了全类型系统分享入口（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`），在相册、微信、文件管理器中点击分享即可直接选择「碰传」。
   * **本机应用提取发送（APK）**：直接读取本机已安装第三方应用的 `base.apk` 并提取发送；接收后支持一键调起系统安装器或删除本地文件与记录。
4. **高速传输优化**
   * Android 10+ 优先尝试通过 `GROUP_OWNER_BAND_5GHZ` 在 5GHz 频段创建 Wi-Fi Direct Group（不支持时自动降级默认频段）。
   * 采用 `256KB` 分块与 `512KB` Socket 缓冲区 + `Mutex` 串行帧协议，支持实时速率与进度计算。
5. **现代简约 UI 与高版本适配**
   * 采用原生 Material 3 控件与矢量图标，兼容 Android 8.0 ～ Android 15+（`minSdk 26` / `targetSdk 35`）。
   * 完整适配 Edge-to-Edge 沉浸式状态栏与手势导航栏避让，支持连接四态（未发现设备 / 正在连接 / 已连接 / 正在传输）展示。

---

## 🛠️ 技术架构

```text
[发送方 ReaderMode] ──(0.2s APDU: SSID / Passphrase / IP / Port / Token)──▶ [接收方 HCE Service]
         │                                                                        │
         ▼                                                                        ▼
[Wi-Fi Direct GO (5GHz优先)] ◀═══════════(Android 10+ 免弹窗直连)═══════════ [Wi-Fi Direct GC]
         │                                                                        │
         └──────────────────▶ [Socket 双工二进制帧长连接 (全双工互传)] ◀───────────┘
```

### 主要源码结构
* `nfc/NfcProtocol.kt`：自定义 AID（`F04E46435348415245`）与扩展长度 APDU JSON 编解码、`NfcHandshakeBus`
* `nfc/ShareHostApduService.kt`：默认待机态 HCE 模拟卡服务
* `nfc/NfcReaderController.kt`：读卡器模式与前台 `ForegroundDispatch` 拦截控制器
* `transfer/WifiP2pConnector.kt`：Wi-Fi Direct 5GHz 优先建组与免弹窗直连管理
* `transfer/SocketTransportManager.kt`：全双工二进制帧流式传输与 `MediaStore` 下载保存
* `ui/MainActivity.kt`：四态连接管理、沉浸式适配、系统分享接入与队列控制
* `ui/AppPickerDialog.kt`：本机已安装应用列表读取与 APK 提取器
* `ui/TransferAdapter.kt`：传输记录卡片展示、复制、打开/安装及删除

---

## 📋 权限说明

| 权限 | 用途说明 |
| :--- | :--- |
| `NFC` | NFC HCE 卡模拟与读卡器握手（普通权限，免弹窗） |
| `NEARBY_WIFI_DEVICES` | Android 13+ 创建与连接 Wi-Fi Direct 热点 |
| `ACCESS_FINE_LOCATION` | Android 8～12 创建与连接 Wi-Fi Direct 热点 |
| `WRITE_EXTERNAL_STORAGE` | 仅 Android 8～9 保存接收文件到下载目录（Android 10+ 使用 `MediaStore` 免权限） |
| `REQUEST_INSTALL_PACKAGES` | 接收 APK 后点击「安装 APK」调起系统安装器 |
| `QUERY_ALL_PACKAGES` | 用于「选择应用」列表读取本机已安装应用的 `base.apk` |

---

## 🚀 构建与运行

1. 克隆本仓库：
   ```bash
   git clone https://github.com/yangxiaoge/nfc_share_anything.git
   ```
2. 在项目根目录配置 `local.properties`（或配置环境变量 `SIGN_KEY_PATH` / `SIGN_STORE_PASSWORD` / `SIGN_KEY_ALIAS` / `SIGN_KEY_PASSWORD`），未配置签名时默认回退使用 Debug 签名：
   ```properties
   sdk.dir=D\:\\Android\\sdk
   # 可选：自定义签名配置（local.properties 已被 .gitignore 忽略，切勿提交到仓库）
   # sign.storeFile=/path/to/your-release.jks
   # sign.storePassword=your_store_password
   # sign.keyAlias=your_alias
   # sign.keyPassword=your_key_password
   ```
3. 编译 Release APK：
   ```bash
   ./gradlew assembleRelease
   ```

---

## ⚖️ 版权、开源协议与合规声明

* **开源协议**：本项目基于 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE) 开源（对除 Anthropic, PBC 及其关联方以外的所有人适用 MIT 风格宽松许可条款），使用或分发时需保留原始版权与许可声明。
* **AI 协作声明**：本项目的 UI 界面设计由 **ChatGPT** 辅助完成，源代码由 **Antigravity** 辅助编写；项目中的自定义矢量图标与工程代码均遵循本仓库 MITNC-1.0 协议开源。
* **合法使用声明**：本项目提供的「提取已安装应用 APK」及文件快传功能，仅用于个人设备间数据迁移、开发调试与技术学习交流。**请严格遵守各软件及文件的原始版权协议与法律法规，切勿用于未授权的商业软件分发或侵权用途。**
* **免责声明**：本软件按“现状”（AS IS）提供，作者及贡献者不对因使用本软件产生的任何数据丢失或间接损失承担责任。
