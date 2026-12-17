# APK 安装助手（ApkInstaller）

面向 Android 9 车机的**手机扫码上传 APK → 车机一键安装**工具。车机端打开一个本地二维码页面，手机（与车机同一 Wi‑Fi / 热点）扫码后浏览器选文件上传，车机端校验并落到 `/data/local/tmp/temp.apk`，点「安装」执行 `pm install -r -d` 并校验结果，最后清理临时文件。

> 下载：[Releases v1.0.0](https://gitee.com/jiuyueji/adb_-apk_-install/releases/tag/v1.0.0)（附件 `ApkInstaller-v1.0.apk`）

## 功能

- **一个按钮打开二维码页面**：点击「打开二维码页面」，弹出离线生成的二维码（ZXing，不联网），内容为 `http://<车机Wi‑Fi地址>:8090/?t=<6位令牌>`。
- **手机网页上传，兼容任意后缀**：网页文件选择不限类型，微信 / QQ 保存的 `xxx.apk.1`、`xxx.apk.2` 等带后缀文件可直接选。上传以原始字节流 PUT 到车机，边收边算 MD5，不经过 Base64 / 表单编码。
- **写入车机 `/data/local/tmp/temp.apk`**：优先走 adbd 内置的 `sync:` 服务（即 `adb push` 使用的二进制通道，不受车机 shell 密码交互影响），写完后用 `md5sum` + `stat -c %s` 与本地校验；失败自动回退到「应用外部目录 + shell cp」和「su cp」。
- **显示已上传 APK**：展示原始文件名、大小、应用图标 / 名称 / 包名 / versionName / versionCode（`PackageManager.getPackageArchiveInfo` 解析，文件名带 `.1` 等后缀也能解析）。
- **一键安装并校验**：执行 `pm install -r -d /data/local/tmp/temp.apk`；成功判定同时要求 pm 输出 `Success` 且安装结果校验通过（`pm path` 存在，并且 PackageManager / `dumpsys package` 的 `versionCode` 与 APK 内一致）。安装流程结束后 `rm -f /data/local/tmp/temp.apk` 并回读确认 `DELETED`，同时清理本地上传副本。
- **可滚动运行日志**：界面底部深色控制台，打印每一步操作和 adb 原始返回（bootstrap 输出、`id`、推送进度、md5 校验、`pm install` 原文、`pm path`、dumpsys、清理结果）。车机（高屏）日志区填满剩余高度内部滚动；手机横屏等短屏整个页面可上下滑动。
- **自动开启无线 ADB**：启动时检测 `127.0.0.1:5555`，未监听则依次尝试 `su` / `sh` 执行
  `settings put global adb_enabled 1; setprop service.adb.tcp.port 5555; setprop ctl.restart adbd`（只写 `service.*`，不写 `persist.*`）。shell 命令走密码交互终端，默认密码 `adb36987`（界面可改并记忆）。
- **网络变化自适应**：HTTP 服务绑定 `0.0.0.0`，换 Wi‑Fi / 热点无需重新绑定；自动监听网络变化刷新二维码和地址，旧页面失效重扫即可。二维码页面提供「切换地址」（多网卡，如 wlan0 / p2p0）和「重启上传服务」按钮；只保留 Wi‑Fi / 热点 AP / 以太网 / p2p 网卡，不会把蜂窝 IP 编进二维码。

## 使用

### 车机端

1. 安装（车机按惯例用 push + pm install，避免个别机型 `adb install -r` 挂起）：
   ```bash
   adb push ApkInstaller-v1.0.apk /data/local/tmp/ApkInstaller-v1.0.apk
   adb shell pm install -r /data/local/tmp/ApkInstaller-v1.0.apk
   adb shell am start -n com.raozh.apkinstaller/.MainActivity
   ```
2. 打开 App，右上角显示 `ADB: 已连接`（首次连接如车机弹出「允许 USB 调试吗？」，勾选「始终允许」并确定；未连接可点「重连ADB」）。
3. 点「打开二维码页面」，让车机与手机处于同一 Wi‑Fi / 热点。

### 手机端

1. 连接与车机相同的 Wi‑Fi 或车机热点，扫描车机屏幕上的二维码。
2. 在网页点选择文件，选中要安装的 APK（`xxx.apk`、`xxx.apk.1` 均可），点「上传到车机」。
3. 网页显示上传进度与车机状态；车机端日志出现 `已写入 /data/local/tmp/temp.apk（…，MD5 与本地一致）` 后，在车机上点「安装」。
4. 安装结束车机会显示 `安装成功 ✓`（含包名 / 版本）或失败原因，并已删除 `/data/local/tmp/temp.apk`。

## 界面说明

| 区域 | 内容 |
|---|---|
| 顶部 | 标题、ADB 状态；「打开二维码页面」「重连ADB」；ADB 密码输入框；当前主地址 |
| APK 卡片 | 已上传 APK 的图标、文件名、大小、包名 / 版本；状态文字；「安装」按钮 |
| 日志 | 深色可滚动控制台，可选中复制，上限约 12 万字符；「清空」按钮 |
| 二维码对话框 | 二维码、完整 URL、其他可用地址、车机实时状态；「切换地址」「重启上传服务」「关闭」 |

## 工作流程

```
手机浏览器 ──PUT /upload?t=TOKEN&name=xxx.apk.1──▶ 车机 App (0.0.0.0:8090)
                                                     │ 写入 files/upload.apk（边收边 MD5）
                                                     │ 解析 APK 信息
                                                     ▼
                                         adb sync 直推 /data/local/tmp/temp.apk
                                                     │ md5sum + stat 校验一致
                                                     ▼
                                            用户点「安装」
                                                     │ pm install -r -d /data/local/tmp/temp.apk
                                                     │ 校验 Success + pm path + versionCode
                                                     │ rm -f 并确认 DELETED，清理本地副本
```

## 目录结构

```
ApkInstaller/
├── AndroidManifest.xml          # 包名 com.raozh.apkinstaller，minSdk/targetSdk 28
├── build.sh                     # aapt2 → javac → d8 → aapt add → zipalign → apksigner
├── res/
│   ├── layout/activity_main.xml # 主界面
│   ├── layout/dialog_qr.xml     # 二维码对话框
│   ├── mipmap/ic_launcher.png
│   └── values/strings.xml
└── src/com/raozh/apkinstaller/
    ├── MainActivity.java        # 界面、状态机、安装校验、日志
    ├── UploadServer.java        # 本地 HTTP 服务（网页 / 上传 / 状态 / 地址枚举）
    ├── QrUtil.java              # ZXing 二维码生成
    ├── LocalAdb.java            # ADB 协议：密码交互 shell + sync 二进制推送
    ├── AdbKeys.java             # 应用自有 ADB RSA 密钥
    ├── AdbPacket.java           # ADB 报文编解码
    └── ShellRunner.java         # 开启无线 ADB 的 su / sh bootstrap
```

## 构建

脚本默认面向 Windows + Git Bash，路径可用环境变量覆盖：

```bash
BUILD_TOOLS=... PLATFORM_JAR=... ZXING_JAR=... KEYSTORE=... bash build.sh
```

依赖：

- Android build-tools（`aapt2`、`d8`、`zipalign`、`apksigner`，实测 35.0.0）
- JDK（实测 21，编译目标 Java 8）与 `android.jar`（API 34 即可）
- [ZXing core 3.5.3](https://repo1.maven.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar)（仅用于生成二维码）
- 一个签名 keystore（默认 `~/.android/debug.keystore`，alias `androiddebugkey`）

> 注意：Windows 下不要把 `MSYS_NO_PATHCONV=1` 带到构建脚本里（`aapt2.exe` 等需要把 `/c/...` 转成 Windows 路径）。

## 常见问题

- **`ADB: 等待授权` / `ADB: 不可达`**：在车机弹窗中点「始终允许」，或点「重连ADB」。车机若未 root 且 `sh` 无 `WRITE_SECURE_SETTINGS` 权限，则无法自动开启 5555。
- **手机扫码打不开**：确认手机与车机在同一网络；车机有多个地址时在二维码对话框点「切换地址」；仍不行点「重启上传服务」。
- **换网络后旧页面打不开**：旧 IP 已不可达，重新扫描车机上的新二维码即可。
- **安装失败**：日志区有完整的 `pm install` 原始返回（如 `INSTALL_FAILED_...`），失败后临时文件也已清理，可修正 APK 后重新上传。
- **APK 解析不到包信息**：可能不是有效 APK 或为 split APK；仍会尝试安装，结果以 `pm install` 输出为准。

## 说明

- 本项目为纯 Java、无第三方依赖除 ZXing core；无线 ADB 的 bootstrap 脚本、ADB 密钥与协议实现沿用 DiPlay 车机端做法。
- 仅用于自有设备调试与安装，请确保在你拥有授权的设备上使用。
