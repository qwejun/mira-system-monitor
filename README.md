# Mira System Monitor

独立的圆屏电脑状态监视器，目标设备为 800x800 Android 圆屏。

## 运行方式

1. 双击构建生成的 `desktop-agent/dist/MiraSystemMonitorAgent.exe`。
2. Windows 防火墙允许 PowerShell 在“专用网络”通信。
3. Android 设备和电脑连接到同一个局域网。当前设备是 Wi-Fi `wlan0`，USB 只用于安装 APK。

电脑端窗口中的“开机启动”使用 Windows 任务计划登录后启动；“后台保活”开启时关闭窗口会转入托盘，HTTP/UDP 服务和硬件采集继续运行。

电脑端 EXE 是独立程序，不依赖 Python、PowerShell 7 或 .NET SDK。源码修改后运行 `desktop-agent/build-exe.ps1` 即可重新生成。

电脑端服务：`http://电脑IP:8789/api/v1/status`

## 下载

- Windows：`release/MiraSystemMonitorAgent.exe`
- Android：`release/MiraSystemMonitor-0.2.0-release.apk`（正式版，401 KB）
- 项目截图：`release/screenshots/`

Android 端通过 UDP 广播自动发现电脑，不需要手动填写地址。以后可以再加手动地址、NAS 网关或 IPv6。

## 构建

依赖 JDK 17+ 与 Android SDK（`platforms;android-34`、`build-tools;34.0.0`），SDK 路径写在 `local.properties`。

```bash
./gradlew assembleDebug     # 调试版，不混淆
./gradlew assembleRelease   # 正式版，R8 混淆 + 资源压缩
```

正式版签名读取仓库根目录的 `keystore.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`），该文件与 `*.jks` 已在 `.gitignore` 中排除，不会进入版本库。没有这个文件时 release 变体仍可构建，只是产物未签名。

签名变更后覆盖安装会失败，需要先 `adb uninstall com.example.mirasystemmonitor`，因此同一个 `keystore.properties` 要长期保留。

电脑端 EXE 用 `desktop-agent/build-exe.ps1` 重新打包；清单里的权限级别是 `asInvoker`，普通权限即可监听局域网端口。脚本需要项目本地的 SDK（`.tools/dotnet`），没有就先用 `dotnet-install.ps1 -Channel 8.0 -InstallDir .tools/dotnet` 装一份。

端口可用环境变量覆盖，方便同一台机器跑第二个实例做对比：`MIRA_HTTP_PORT`、`MIRA_UDP_PORT`。运行日志写在 `%LOCALAPPDATA%\MiraSystemMonitor\agent.log`（超过 512 KB 轮转为 `.log.1`），端口占用、传感器初始化失败这类问题都在里面，窗口标题下方也会直接显示。

## 当前数据

- 下载速度、上传速度
- CPU 占用
- 内存占用和已用/总量
- 当前首选网络接口：`ETHERNET` 或 `WI-FI`
- 温度和风扇：Windows 通用接口不提供时显示 `--`，后续可按主板/硬件补充

## UI 约束

仪表盘按参考图使用 360dp 设计坐标：顶部蓝/红网络区，中部绿 CPU 与橙 RAM，底部温度、风扇和监控时间。整个 View 在圆屏内全屏铺满，不绘制参考图最外层装饰边框，也不使用普通矩形卡片布局。
