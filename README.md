# <img src="docs/icon.svg" width="48" alt="App 图标"> StarDash · 23 款五菱星光适配版

基于 [Echan1208/SGMW-StarDash_XingCheJiLu](https://github.com/Echan1208/SGMW-StarDash_XingCheJiLu)（MIT）的适配分支，面向 **2023 款上汽通用五菱星光 150 进阶版**车机（Android 9 / API 28 / MT8666 / arm64-v8a）。

本分支以**完全替代「哨了个兵 + bridge」**为目标：不依赖任何外部桥接服务，使用自包含 Frida 注入器与自研 hook 脚本从原车 360 服务零拷贝取流，并结合直连 VHAL 属性与系统日志降级读取车辆状态。

> [!WARNING]
> **本项目是个人非官方应用，仅供自有车辆的技术研究与测试使用。** 它不是原厂功能，也不能替代经过认证的行车记录仪。录像可能中断或丢失，请勿将其作为唯一的事故记录手段。使用前请阅读[免责声明](#免责声明)。

上游 2025 款原始说明见 [README.upstream.md](README.upstream.md)；23 款适配细节见 [23 款星光适配说明](docs/23款星光适配说明.md)。

---

## 适用范围

| 项目 | 说明 |
|---|---|
| 适用车型 | **2023 款五菱星光 150 进阶版**，需配备原厂 360 全景影像 |
| 车机环境 | Android Automotive 9（API 28）、arm64-v8a、MT8666 |
| 上游 2025 款 | 上游 README 中的 2025 款说明不适用于本分支；本分支针对 23 款重做取流与信号适配 |
| 其它车型 | 未测试，不建议安装 |
| 前置条件 | 车机已开启 ADB 调试并具备 root（`adbd root`），App 首次启动会自我授权、部署取流器并预埋 ADB 自恢复权限 |

> 本分支依赖车机系统若干内部接口。车机 OTA 后这些接口可能被修改或移除，导致部分功能失效。

## 功能特点

**录制与画面**
- 四路 360 画面零拷贝取流，硬件编码为 **1280×1008 H.264 / 8 Mbps**，固定 H.264（MT8666 的 HEVC 编码器上限仅 640×480，且 RTMP 经典视频标签仅支持 H.264）
- 行车分段时长、缩时分段时长在设置页可调；事件片段上限固定 2 分钟
- 停车监控：挂 P 挡一段时间后转缩时录影 + 画面变动事件录制（含触发前约 5 秒预卷）
- 断电恢复：写入中文件带 `.tmp` + `.idx` 索引，重启自动修复，最多损失最后约 2 秒
- 车辆状态烧录、摄像头位置标注、U 盘存储与配额、循环覆盖与片段锁定、回放与批量管理、侧后方来车预警、悬浮画面、哨兵模式、状态栏录像图标、开机自启（继承自上游）

**23 款适配新增**
- **录制状态悬浮窗**：可自由拖动、位置持久化，显示录制中 / 等待画面 / 已暂停等状态
- **`.mp4.1` 录像后缀**：新录像写入 `.mp4.1`，MediaStore 无 MIME 映射，车机自带播放器不再索引；回放列表与配额统计同时兼容旧 `.mp4`
- **局域网播放（默认关闭）**：只读 HTTP 服务，支持 HTTP Range（必要：`moov` 位于文件尾），同一局域网内用浏览器查看、播放、下载；页面含类型分布、日期分组、搜索与筛选，无外部依赖
- **RTMP 实时推流（默认关闭）**：旁路主编码器 H.264 样本，自实现 RTMP/AMF0/AVC 封装，支持断线重连；设置页可填服务器地址并查看实时状态
- **自动启用 ADB（默认开启）**：启动后检查本机 adbd 的 `127.0.0.1:5557`，未监听时通过 `Settings.Global.ADB_ENABLED` 让系统重启 adbd；ADB 正常时预埋 `WRITE_SECURE_SETTINGS` 与 `persist.adb.tcp.port`，设置页显示状态并可关闭
- **任意车速注入与取流**：启动时仅在静止（P 挡或车速 0）唤醒一次原厂 360 界面以打开相机，之后由 hook 在客户端收帧期间把相机「关闭」状态改写为保持开启；原厂 360 界面的显示逻辑不被屏蔽，行驶中也能持续取流

## 工作原理

```
原车 360 服务 (avm3d_service)
        │  frida-inject + assets/stardash_capture.js
        │  memfd ring + SCM_RIGHTS，/data/local/tmp/stardash_capture.sock
        ▼
  AvmSource (5120×960 YUV_420_888，四路顺序 0,2,3,1)
        │  NEON 缩放与拼接
        ▼
  MediaCodec H.264 硬件编码 ──► Mp4Writer (.mp4.1) ──► 内部存储 / U盘
        │                    └──► RtmpPublisher (可选，默认关)
        └──► LanVideoServer (可选，默认关，仅只读 HTTP)
```

车辆信号：直连 `CarPropertyManager` 读取车速、档位、方向盘角度、油门、刹车与电子手刹；转向灯 / 灯光 / 车门等无直连属性的信号通过 `dumpsys car_service **All Events` 每 1.5 秒降级读取。巡航状态不再处理。

## 编译

不使用 Gradle，仅依赖 JDK 17、Android SDK Build-Tools 与 Zig（cmdline 工具链）：

- Linux / macOS：`./build.sh`（JDK 17、Build-Tools 34.0.0、Platform 33、Zig 0.13.0）
- Windows：建议在 WSL / MSYS2 下运行 `build.sh`；本机 Git Bash 构建脚本含个人路径，未纳入公开仓库

首次编译会自动下载并校验 ncnn 预编译库，生成本地签名密钥 `release.keystore` 与 `StarDash.apk`。签名口令可通过环境变量 `STARDASH_KEYSTORE_PASS` 指定；`release.keystore`、`*.apk`、`build/`、`third_party/` 均已被 `.gitignore` 排除，**请勿提交任何签名密钥或构建产物**。

安装包约 27 MB，其中 `assets/frida-inject.gz` 占 21.6 MB（自包含 Frida 注入器，解压后 49.4 MB），用于脱离外部 frida-server 独立运行。

## 安装

```bash
adb connect <车机IP>:5557
adb install -r StarDash.apk
```

首次打开会自动补齐权限并部署取流器；若车机未开放 root，首页会提示所需授权命令。

设置页调试启动参数（可选，仅在 adb 下显式传入时生效，两个开关默认均为关闭）：

```bash
adb shell am start -n com.sgmwstarlight.stardash/.MainActivity \
    --ez rtmp true --es rtmpUrl rtmp://<主机IP>:1935/live/stardash \
    --ez lan true --ei page 2
```

开启局域网播放后，设置页会列出设备全部可用 IPv4 地址，浏览器访问 `http://<设备IP>:8080/`。

## 已知限制

- **固定 H.264**：设置页保留「视频编码」选项但禁止切换 H.265；MT8666 的 HEVC 仅支持 640×480，且 RTMP 经典视频标签无 HEVC codec id。
- **RTMP 仅 H.264**：如需 H.265 推流，需改用 Enhanced RTMP（`hvc1` FourCC）或 SRT，并要求服务端与播放端同时支持；当前未实现。
- **局域网播放无鉴权**：仅适用于可信车机 / 家庭局域网，服务只读、固定监听 8080 端口，不写任何文件；请勿暴露到公网。
- **两个网络功能默认关闭**：RTMP 与局域网播放均需手动在设置页开启；关闭时设置页不显示访问地址，只显示「未启动」。
- **需要 root 保活**：`CaptureSupervisor` 每 1.25 秒快速保活取流注入；无 root 环境下会反复自检失败，无法取流。
- **ADB 自恢复有前提**：首次安装必须在 ADB 开启状态下启动过一次，才能通过 `pm grant` 预埋 `WRITE_SECURE_SETTINGS`；若从未预埋且 ADB 已关闭，普通应用受 SELinux 限制无法自行开启 ADB，仍需从外部开启一次。
- **后台相机常开的代价**：只要 StarDash 客户端在收帧（断开后有 15 秒重连宽限），原厂 AVM 相机就保持开启，功耗与发热高于原厂默认策略；StarDash 退出后相机控制权交还车机。首次激活仍需要一次静止状态下的原厂 360 界面唤醒。
- **信号实时性**：灯光 / 转向 / 车门依赖 1.5 秒 dump 降级，存在延迟；巡航状态不支持。
- **预览掉帧**：取帧每 400 ms、界面每 500 ms 拉取一次（约 2–2.5 fps），为设计上的节流，不影响 25 fps 录像。
- **测试机 MIUI 限制**：部分 MIUI 设备会拒绝悬浮窗 appop 与 `input` 事件注入，需在系统设置中手动授予悬浮窗权限。
- 摄像头视角标定基于单台车，不同车辆可能有偏差；来车预警仅辅助，不能代替原厂盲区监测。

## 项目结构

```
├── AndroidManifest.xml
├── build.sh                    编译脚本（不使用 Gradle）
├── THIRD_PARTY_NOTICES.md      第三方组件说明
├── licenses/                   第三方许可证全文（ncnn、NanoDet、Frida）
├── docs/23款星光适配说明.md     23 款适配技术说明
├── probe_23.sh                 车机只读诊断脚本
├── assets/
│   ├── frida-inject.gz         Frida 17.4.0 官方 arm64 注入器（wxWindows Licence 3.1）
│   ├── stardash_capture.js     自研零拷贝取流 hook 脚本
│   ├── nanodet.param / .bin    NanoDet 模型（Apache-2.0）
│   └── bar/                    状态信息栏图标
├── native/dash.c, bsd.c        NEON 画面处理、ncnn 目标检测
├── stubs/                      车机系统接口编译占位类（不打包进 dex）
└── src/com/sgmwstarlight/stardash/
    ├── AvmSource.java          零拷贝取流客户端
    ├── CaptureSupervisor.java  注入器部署与快速保活
    ├── RootShell.java          本机调试服务 self-root
    ├── AdbGuard.java           本机 adbd 端口守护与自恢复
    ├── Recorder.java           取流、编码、分段、停车监控状态机
    ├── Mp4Writer.java          MP4 封装与断电修复
    ├── Storage.java            录像扫描、配额与 .mp4.1 后缀
    ├── RtmpPublisher.java      自实现 RTMP / AMF0 / AVC 推流器
    ├── LanVideoServer.java     只读局域网 HTTP 播放服务与网页
    ├── VehicleState.java       直连 VHAL 与日志降级读取
    ├── RecordStatusOverlay.java 可拖拽录制状态悬浮窗
    ├── RecorderService.java    前台服务，串联各模块
    ├── MainActivity.java       录像 / 回放 / 设置界面
    └── ...                     其余界面、播放器、权限与工具类（继承自上游）
```

## 免责声明

**安装或使用本 App 之前，请仔细阅读以下条款。安装或使用即表示你已阅读、理解并同意全部内容。**

1. **仅供测试**：本项目只用于技术研究和测试，是**非官方**应用，**不是**原厂功能，也不能代替经过认证的行车记录仪或任何原厂安全配置。
2. **不保证录像完整**：本 App 按"现状"提供，不保证录像在任何情况下都能完整录制、保存或读取。录像可能因车机休眠、断电、存储空间不足、系统升级、程序故障等原因中断或丢失。**请不要把本 App 作为唯一的事故记录手段**，也不保证录像能在任何场合被采信。
3. **驾驶安全**：请勿在驾驶过程中操作本 App。悬浮画面、侧后方来车预警和开门预警仅用于辅助，可能存在延迟、卡顿、画面变形、漏报或误报，**请始终以后视镜和实际路况为准**，开门前亲自观察后方，专心驾驶。
4. **不承担责任**：车机安装本 App 后出现的**任何故障、数据丢失、功能异常、交通事故、人身伤害或财产损失**，以及由此引起的保修纠纷、法律责任，均由使用者自行承担，**作者及贡献者不承担任何责任**。
5. **隐私与法规**：录像（尤其是停车监控）可能拍摄到他人及其车辆。使用者应自行了解并遵守当地关于录音录像、个人信息保护等方面的法律法规，不得将录像用于任何违法用途。开启局域网播放或 RTMP 前，请确认仅接入可信网络。
6. **保修风险**：开启车机调试模式、获取 root、安装第三方应用，可能影响车辆或车机的官方保修。请自行评估风险。
7. **非官方项目**：本项目是个人开源项目，与上汽通用五菱汽车股份有限公司及其关联公司**没有任何关联**，也未获得其授权或认可。文中提到的品牌和车型名称仅用于说明适用范围，其商标归各自权利人所有。

## 许可证与致谢

- 本项目代码：[MIT License](LICENSE)，Copyright (c) 2026 Echan1208；本适配分支保留原版权声明。
- 上游项目：[Echan1208/SGMW-StarDash_XingCheJiLu](https://github.com/Echan1208/SGMW-StarDash_XingCheJiLu)
- 第三方组件（ncnn、NanoDet、Frida）许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 `licenses/`。
