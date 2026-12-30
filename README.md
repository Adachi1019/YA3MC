# YA3MC

<img src="assets/yaqmc-logo.png" alt="YA3MC 图标" width="96" align="right">

**轻量三平台音乐客户端（QQ 音乐 / 网易云音乐 / 酷狗音乐概念版），专注流畅听歌与低功耗后台播放。**

[![Latest Release](https://img.shields.io/github/v/release/Adachi1019/YA3MC?label=Release)](https://github.com/Adachi1019/YA3MC/releases/latest)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20%7C%20ARM64-3DDC84?logo=android&logoColor=white)](https://github.com/Adachi1019/YA3MC/releases/latest)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg)](LICENSE)
[![Fork of](https://img.shields.io/badge/Fork%20of-YAQMC%2FYAQMC--Android-24292F?logo=github)](https://github.com/YAQMC/YAQMC-Android)

> 本项目 Fork / 基于 **[YAQMC/YAQMC-Android](https://github.com/YAQMC/YAQMC-Android)** 修改扩展而来，并参考了 [md3Music](https://github.com/zzyoxml/md3Music) 与 [KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi) 等开源项目的酷狗概念版协议实现。

## 下载与安装

前往 **[Releases 最新版本](https://github.com/Adachi1019/YA3MC/releases/latest)** 下载安装包：

- **安装包**：`YA3MC-v0.2.1-arm64-v8a.apk`（`14.82 MB`，R8 优化版）
- **应用包名**：`org.ya3mc.android`（可与原版 `org.yaqmc.android` 共存；源码与 JNI 命名空间保留 `org.yaqmc.android`）
- **系统要求**：Android 8.0（API 26）及以上，ARM64（`arm64-v8a`）
- **SHA-256**：`802ac68d1d26f1bd080b93d2cc7f4f5444cb9f38ca575f1e82b96c7bb983f53a`

> 提示：由于不含上游维护者正式签名私钥，本仓库发布的安装包使用本地调试签名构建并开启完整 R8 优化与资源压缩；同一套签名后续可直接覆盖升级并保留数据。

## 三平台登录

- **QQ 音乐**：支持 QQ 音乐扫码登录、手机号登录（含应用内安全验证）以及 QQ / 微信授权登录，读取会员权益、收藏、歌单、最近播放与官方收听统计。
- **网易云音乐**：支持扫码登录与 Cookie 导入，读取收藏、歌单、最近播放、歌词、评论与音质信息，并支持播放记录上报。
- **酷狗音乐概念版**：支持扫码登录（含防竞态轮询与自动重试）、手机号验证码登录及 Cookie 导入；账号页内置**一键双步签到领 VIP**（领取畅听 VIP + 升级概念版 VIP），支持歌曲收藏、歌单增删改、评论查看、歌词缓存、最近播放以及三通道听歌记录上报（CSCC + 播放历史 + 概念版听歌领 VIP 任务）。

## 主要功能

- **统一播放体验**：
  - 播放模式精简为 **顺序播放 / 随机播放 / 单曲循环** 三档；**顺序播放与随机播放**在播完列表最后一首后都会自动从头循环继续播放，无需单独切换「列表循环」。
  - 重启自动恢复上次播放模式与完整播放队列（无 200 首限制，原子文件持久化）、曲目与播放进度。
  - 支持音质偏好设置、当前曲目临时切换音质、离线下载播放（网易云）、睡眠定时、队列插播/移除/拖拽排序及跨平台加入队列保护。
- **歌词与系统集成**：
  - AMLL 逐行 / 逐字歌词渲染（`withFrameNanos` 帧同步），支持翻译、罗马音、时间偏移与自定义样式预设。
  - 支持 Lyricon（词幕）与系统状态栏 / 灵动岛歌词显示，以及通知栏、锁屏与蓝牙控制。
- **统一收听统计**：
  - 合并记录 **QQ 音乐 + 网易云音乐 + 酷狗音乐** 三平台有效收听时长、完整/有效播放次数、最常听歌曲/歌手/专辑、音质分布与音乐来源分布。
  - 「每日收听趋势」默认锚定**最近一天在最右侧**，支持近 7 天 / 近 30 天 / 近 365 天 / 全部切换，显示紧凑清晰无截断。
  - 支持 **导出 JSON / CSV** 与 **导入 JSON**（无 Root 可完整迁移三平台统计，自动去重、幂等不重复计次）。
- **内置后台省电优化**（默认启用，无需额外开关）：
  - 网易云与酷狗共享进程内 ARM64 NEON Rust FLAC 解码与短 PCM 缓冲。
  - `DefaultLoadControl` 30–60s / 32MB 突发预缓冲 + 动态调度 + DSP 硬件 Audio Offload + `WAKE_MODE_NONE`。
  - 后台 20s 低频校准、空闲 2 分钟自动释放 ExoPlayer、Doze 安全立即预入队、32 条线程安全 LRU 播放地址缓存、酷狗备用 CDN 无缝故障转移及引擎切换自动停掉闲置内核。
- **外观与诊断**：
  - Material 3 Expressive、莫奈动态取色、浅色 / 深色主题与自定义背景；内置应用内更新检查与诊断包导出。

## 从旧版 YAQMC 迁移统计

因为包名变更（`org.yaqmc.android` → `org.ya3mc.android`），安卓将其视为独立应用。如需无 Root 迁移听歌统计：

1. 在旧版（含导出修复版）`我的 → 收听统计 → 全部` 中点击 **「导出 JSON」** 保存文件；
2. 在 **YA3MC** 的 `我的 → 收听统计` 中点击 **「导入 JSON」** 选择该文件（可同时保留 QQ 音乐、网易云、酷狗三平台时长与榜单；账号登录态需在新版重新登录一次）。

## 构建说明

本项目使用 Kotlin / Jetpack Compose、Media3、Coil、Lyricon 与预构建 Rust Core（`libyaqmc_core.so`）。在已配置 JDK 21 与 Android SDK 的环境中，于 `apps/android` 目录执行：

```bash
./gradlew :nativeApp:assemblePerf
```

详细开发指南见 [docs/development.md](docs/development.md)。

## 来源与许可

- 上游项目：[YAQMC/YAQMC-Android](https://github.com/YAQMC/YAQMC-Android)（[YAQMC](https://github.com/YAQMC/YAQMC)）
- 协议参考：[zzyoxml/md3Music](https://github.com/zzyoxml/md3Music)、[MakcRe/KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi)
- 本项目与腾讯 / QQ 音乐、网易云音乐、酷狗音乐没有从属或合作关系，歌曲访问和音质取决于原平台账号权益与地区限制。
- 许可协议：[GPL-3.0-or-later](LICENSE) · [鸣谢](ACKNOWLEDGEMENTS.md) · [第三方声明](THIRD_PARTY_NOTICES.md) · [对应源码说明](CORRESPONDING_SOURCE_POLICY.md)
