<div align="center">

<img src="icon/openmonitor_logo.svg" width="128" height="128" alt="OpenMonitor Logo" />

# OpenMonitor

**基于 Jetpack Compose & Material 3 强大的 Android 系统监控工具**

实时监控 CPU、GPU、电池、帧率、温度、内存和进程 — 支持 ROOT、Shizuku 和 ADB 模式。

[![Release](https://img.shields.io/github/v/release/1orz/OpenMonitor?include_prereleases&logo=github&label=Release)](https://github.com/1orz/OpenMonitor/releases/latest)
[![Android](https://img.shields.io/badge/Android-7.0%2B-brightgreen?logo=android&logoColor=white)](https://developer.android.com/about/versions/oreo)
[![Stars](https://img.shields.io/github/stars/1orz/OpenMonitor?style=flat&logo=github&label=Stars)](https://github.com/1orz/OpenMonitor/stargazers)
[![License](https://img.shields.io/github/license/1orz/OpenMonitor?label=License)](https://github.com/1orz/OpenMonitor/blob/main/LICENSE)

[**下载**](https://github.com/1orz/OpenMonitor/releases/latest) · [**问题反馈**](https://github.com/1orz/OpenMonitor/issues) · [**QQ频道(中文)**](https://pd.qq.com/s/ft7tc3xae) · [**QQ群(中文)**](https://qm.qq.com/cgi-bin/qm/qr?k=Kx6t5VIe6vwKSyk6gsf2CGCABO3V7qfe&jump_from=webapi&authKey=Qq+pLqZq/1Px+1g/r49xi2QDzcCfxxiH6kK5c2qdTNMvnggkmbbq6Aptw8oKruyz) · [**Telegram(中/英)**](https://t.me/OpenMonitor) · [**官网**](https://om.cloudorz.com/)

[**English**](README.md) | **简体中文** | [**日本語**](README_ja.md)

---

</div>

## Star 趋势

<div align="center">

[![Star History Chart](https://api.star-history.com/svg?repos=1orz/OpenMonitor&type=Date)](https://star-history.com/#1orz/OpenMonitor&Date)

</div>

---

## 特性亮点

- 实时监控 CPU、GPU、电池、帧率、内存、温度和进程
- 多种权限模式：ROOT（Magisk / KernelSU / APatch）、Shizuku、ADB 和基础模式
- 悬浮窗覆盖层，跨应用实时监控
- 快捷设置磁贴和桌面小组件，一键访问
- 帧率录制，支持卡顿检测、会话回放、图片/CSV 导出
- 完整硬件参数，内置 900+ SoC 数据库，Vulkan 和 OpenGL 枚举
- 蜂窝网络分析 — 多 RAT 信号、RRC / NAS / IMS 信令抓取、modem 事件、PCAP 导出
- 基于硬件的密钥认证与设备完整性校验
- Material 3 动态主题，支持跟随系统 / 浅色 / 深色 / AMOLED 四种模式
- 支持英语、简体中文、繁体中文、日语四种语言

---

## 目录

- [快速开始](#快速开始)
- [权限模式](#权限模式)
- [功能详解](#功能详解)
  - [总览仪表盘](#总览仪表盘)
  - [CPU 分析](#cpu-分析)
  - [电池](#电池)
  - [帧率录制](#帧率录制)
  - [进程管理](#进程管理)
  - [硬件信息](#硬件信息)
  - [蜂窝网络](#蜂窝网络)
  - [悬浮窗监控](#悬浮窗监控)
  - [快捷磁贴与桌面小组件](#快捷磁贴与桌面小组件)
- [隐私政策](#隐私政策)
- [参与贡献](#参与贡献)
- [许可证](#许可证)

---

## 快速开始

1. **下载** — 从 [GitHub Releases](https://github.com/1orz/OpenMonitor/releases/latest) 下载最新 APK 并安装。
2. **启动** — 首次打开会显示隐私协议，阅读并同意后继续。
3. **选择权限模式** — 应用会自动检测可用的权限框架（ROOT、Shizuku、ADB），并推荐最佳选项。如果没有特权访问，基础模式也可以提供核心监控功能。
4. **开始探索** — 底部导航栏分为三个标签：
   - **功能** — 访问所有监控模块（硬件信息、电池、帧率、进程、悬浮窗、密钥认证等）
   - **总览** — 实时仪表盘，一目了然所有关键指标
   - **设置** — 配置主题、语言、权限模式、触觉反馈等

---

## 权限模式

OpenMonitor 会自适应设备可用的权限，并优雅降级：

| 模式 | 工作方式 | 可用功能 |
|:-----|:---------|:---------|
| **ROOT** | 通过 Magisk / KernelSU / APatch 获取完整特权。Rust 守护进程通过 libsu 自动启动。 | 全部功能 — 帧率、杀进程、GPU 频率、完整温度、悬浮窗、电池电流/功率 |
| **Shizuku** | 通过 Shizuku 管理器委托权限。守护进程以 Shizuku UserService 运行。 | 帧率监控、进程管理、增强指标 |
| **ADB** | 通过 `adb shell` 手动启动服务端，无需安装额外应用。 | 与 Shizuku 相同，适用于无 ROOT 的设备 |
| **基础** | 不需要任何特殊权限。 | CPU 负载/频率、内存、电池基础信息（来自可读的 sysfs） |

> 可随时在 **设置 > 系统 > 权限模式** 中切换。

---

## 功能详解

### 总览仪表盘

总览页面提供设备实时状态的全面快照：

- **CPU** — 总负载百分比（颜色编码：绿色 < 50%、黄色 < 80%、红色 >= 80%）、平均频率（MHz）、温度、在线/总核心数，以及每个核心的迷你状态指示
- **内存** — 弧形仪表盘显示使用率，物理 RAM 已用/总量、可用内存、Swap 使用量、ZRam 压缩比
- **GPU** — 型号名称、当前/最大频率、负载百分比进度条、当前调度器
- **SoC 信息** — 设备名称、厂商 Logo、SoC 型号、制程工艺标签、架构、ABI、CPU 簇配置
- **缓存** — L1D / L1I / L2 / L3 缓存大小、ARM NEON 支持状态
- **系统信息卡片** — 功率（W）、电池电量和电压、温度、Android 版本、系统运行时间

所有指标实时更新，仪表盘旨在让你快速了解设备整体状态。

### CPU 分析

详细的逐核 CPU 分析，可从总览或硬件信息进入：

- **簇视图** — 按簇（小核 / 大核 / 超大核）分组，显示每簇的调度器、频率范围（最小–最大 MHz）和平均负载
- **逐核状态** — 每个核心显示编号、微架构名称、当前负载百分比、频率（MHz）、在线/离线状态
- **SoC 详情** — 硬件 ID、架构、ABI、调度策略、完整簇配置和频率范围
- **缓存层级** — 每核/每簇的 L1D / L1I / L2 / L3 大小

### 电池

深度电池分析，支持历史记录追踪：

- **状态卡片** — 当前电量百分比、电压（V）、温度（带颜色编码的健康指示）、预估剩余/充电时间
- **历史图表** — 折线图显示电池电量随时间变化，可通过筛选按钮选择时间范围
- **放电分析** — 选定时间段内的趋势可视化，帮助了解耗电模式
- **应用耗电排行** — 按应用显示电池消耗，附带应用图标、预估耗电百分比和毫安时（需要使用情况统计权限 — 未授权时应用会提示你开启）
- **CSV 导出** — 通过分享按钮导出电池历史数据为 CSV 文件

### 帧率录制

专业级帧率监控和会话管理：

**开始录制**
1. 进入 **功能 > 帧率录制**
2. 打开 **帧率悬浮窗** 开关，启用悬浮窗叠加层
3. 打开你要测试的游戏或应用 — 悬浮窗会显示实时帧率
4. 测试完成后，返回 OpenMonitor 结束会话

**会话列表**
- 所有会话以卡片形式展示，显示应用图标、应用名、平均帧率、时长和时间戳
- 帧率质量颜色编码：绿色（>= 50 fps）、黄色（>= 30 fps）、红色（< 30 fps）
- 长按进入多选模式，支持批量删除
- 点击编辑图标可重命名会话

**会话详情与分析**

点击某个会话可打开完整的分析视图：

- **设备信息** — CPU 平台、设备型号、操作系统版本
- **会话信息头** — 应用图标、名称、版本、包名、屏幕分辨率、时间戳、时长
- **六项关键指标**：
  - 最大 / 最小 / 平均帧率（颜色编码）
  - 帧率方差（标准差）
  - 流畅度（>= 45 fps 帧的占比）
  - 5% Low（最低 5% 分位数）
  - 最高电池温度
  - 平均功耗（W）
- **应用切换时间线** — 水平可滚动条，显示录制期间前台应用切换和时间段
- **交互式图表**（通过设置图标切换）：
  - 帧率与温度（CPU 温度、GPU 温度、CPU/GPU 使用率）
  - 帧时间（最大帧时间，毫秒）
  - CPU/GPU 使用率（总 CPU、GPU、各簇负载）
  - CPU/GPU 频率（各簇频率、GPU 频率）
  - 卡顿图表（每帧卡顿和大卡顿增量）
  - 功耗/电量（功率 W、电量 %）
  - 电池电流（mA，最大/最小/平均值）
  - 温度（CPU、GPU、电池）
- 每个图表支持 **显示/隐藏单独数据系列** 以聚焦分析
- 所有图表支持 **滚动和缩放**

**导出选项**
- **保存为 PNG** — 生成包含所有图表、设备信息和带二维码品牌横幅的可分享图片
- **保存为 CSV** — 导出原始数据为电子表格格式，用于外部分析

### 进程管理

实时进程监控和管理功能：

- **搜索** — 通过搜索栏按名称过滤进程
- **过滤模式** — 在「全部进程」和「仅应用」（已安装应用）之间切换
- **排序选项** — 按 CPU %、内存（MB）、名称（字母序）或 PID 排序
- **进程列表** — 每条记录显示应用图标（或默认图标）、进程名、PID、CPU 使用率（颜色编码：绿色 < 5%、黄色 5–20%、红色 > 20%）和内存占用（MB）
- **进程详情** — 点击任意进程可查看详细信息
- **进程计数** — 顶部显示当前过滤后的进程总数

> 在 ROOT 和 Shizuku 模式下可使用进程终止功能。

### 硬件信息

全面的设备硬件参数：

- **处理器** — 厂商 Logo、SoC 名称、制程工艺标签、核心数、64 位标签、各簇 CPU 配置和频率范围、调度器、架构、ABI。可跳转至 CPU 分析页面。
- **GPU** — 型号/渲染器名称、芯片 ID、厂商、GMEM 大小、着色器核心数、总线宽度、L2 缓存（Mali GPU）。提供 **Vulkan 特性** 和 **OpenGL ES 特性** 查看入口。
- **显示** — 分辨率、刷新率、PPI、物理尺寸（英寸/毫米）、宽高比、密度等级、广色域、HDR 能力、面板名称。列出所有支持的分辨率和刷新率。
- **内存** — RAM 大小标签（取整为市场容量）、使用进度条（总量/已用/可用）。ZRam 部分显示压缩比（如可用）。
- **存储** — 市场容量、存储类型（如 UFS 3.1）、使用进度条、分区明细及使用空间、文件系统类型、块大小。

**Vulkan 信息页面** — GPU 能力深度查看：
- 设备身份（名称、厂商、设备 ID、类型、API 版本、驱动版本）
- 内存堆及 device-local 标记
- 限制参数（最大图像尺寸、计算调用数、缓冲区范围、各向异性）
- 核心特性（robust buffer access、几何/细分着色器、多视口等）
- 队列族及标志位和时间戳位数
- 完整的设备和实例扩展列表

### 蜂窝网络

针对蜂窝射频的深度检视，覆盖信号、原始信令和 modem 事件。页面顶部带 SIM 卡选择器（双卡机型可切槽位），下方四个子标签：

**Device（设备）** — 射频与 modem 状态快照

- **DIAG 会话卡** — 显示 modem 直采链路（AF_QIPCRTR / QMI）是否就绪；守护进程离线时自动折叠，回退到公开 Telephony API
- **服务网络** — 运营商、PLMN、MCC/MNC、当前 RAT（NR5G / LTE / WCDMA / GSM）、LTE CA 是否激活、NR5G ARFCN
- **服务小区（modem 侧）** — LTE Global Cell ID、ECI、TAC、PCI、UE 状态；NR5G NCI、PCI、ARFCN
- **RF 频段 / 信道** — 每个 RAT 当前激活的频段和信道
- **Rx 接收链** — Rx0…Rx3 分通道相位拆分、Tx 通道在网状态（in-traffic / idle），公开 API 拿不到，只能走 modem DIAG
- **频段能力** — 支持的 LTE 频段位图、完整支持频段列表、NR5G FR1 频段
- **Modem 标识** — Baseband 版本、Operating Mode、VoLTE / 视频通话 / Wi-Fi Calling 开关状态
- **字段可用性诊断** — 每个字段挂一个「可用 / 锁定 / 不支持」徽章，点开会解释当前权限模式下为什么解锁不了，决策清晰

**Network（网络）** — 按 RAT 自适应的服务 / 邻区视图

页面会跟随当前 SIM 的服务 RAT 自适应切换，**只**显示真实附着的那个 RAT（NR / LTE / GSM / WCDMA / TD-SCDMA），不像传统应用那样硬塞多个固定标签：

- **服务小区配置** — PCI / EARFCN / NRARFCN / UARFCN / ARFCN、频段、带宽（MHz）、CQI，以及各 RAT 标识符（TAC / ECI / NCI / LAC / CI / BSIC / PSC）
- **实时信号** — RSRP / RSRQ / RSSI / SINR（LTE）以及 SS-RSRP / SS-RSRQ / SS-SINR / CSI-RSRP（NR5G）实时趋势曲线
- **邻区列表** — 检测到的邻区柱状图，附 PCI 和信号强度
- **载波聚合矩阵** — 每个 CC 的角色（PCC / SCC）、状态（已激活 / 已去激活）、上下行带宽、上行信道
- **NR 频段桶 + NSA 状态** — Low / Mid / High / mmWave 分类，NSA / SA 状态

**Signaling（信令）** — 原始协议抓取

实时抓取 modem 侧 RRC / NR-RRC / NAS / NR-NAS / IMS 信令：

- **流式列表** — 可滚动消息列表，显示方法名、方向（UL / DL）、RAT、字节长度；自动滚到底，手动上滑会暂停跟随，停止滚动后再恢复
- **筛选条** — 协议族（IMS / RRC / 5G-RRC / NAS / 5G-NAS / 其他）+ 方向 + 模糊搜索（方法名 / IE / 十六进制）
- **详情面板** — Channel、方向、RAT、Log Code、PCI、EARFCN/ARFCN、完整 PDU 字节；接入 ASN.1 解码器的报文展开为字段树，IMS 的 SIP 报文渲染完整头部
- **PCAP 录制** — 点「录制」开始抓包，再点停止后生成 `.pcap` 可分享或复制路径，直接拖进 Wireshark 打开
- **批量导出** — 长按进入多选模式，可把所选报文打包导出为结构化 JSON

**Events（事件）** — Modem 侧状态机日志

- 实时记录 attach / detach / 切换 / 小区重选 / 通话建立 / IMS 注册等事件
- 结果芯片：成功 / 失败 / 进行中
- 每条事件详情：时间戳、RAT、类别、类型、结构化负载

> **权限覆盖说明**：Telephony API 数据（PCI、EARFCN、RSRP/RSRQ、服务小区基本信息）任何机型都能拿。Modem 直采 DIAG（Rx 链路、频段位图、Baseband、原始信令、modem 事件）目前**仅高通骁龙平台 + ROOT 或 Shizuku 模式**下可用，Device 标签的「字段可用性」面板会显式标出哪些字段在当前模式下能解锁。
>
> **必需权限**：首次进入会要电话状态和位置权限，没有的话系统会脱敏小区 ID 和信号强度，root 也救不回来。

### 悬浮窗监控

始终置顶的悬浮监控覆盖层：

- **多种监控项** — 可分别开关帧率、CPU、内存、GPU 和温度的悬浮显示
- **权限处理** — 如果未授予悬浮窗权限，会显示卡片引导你前往系统设置开启
- **快速访问** — 也可通过快捷设置磁贴一键切换

悬浮窗在所有应用上方保持可见，非常适合游戏或跑分时使用。

### 快捷磁贴与桌面小组件

**快捷设置磁贴**

- 在快捷设置面板中添加 "Monitor" 磁贴
- 点击即可开关悬浮监控覆盖层
- 显示悬浮窗开启/关闭状态

**桌面小组件**

- 展示三项关键指标：CPU 负载 %、CPU 温度、内存使用率 %
- 自动刷新；点击任意指标即可打开 OpenMonitor
- 轻量级 — 直接读取 `/proc/stat`、`/sys/class/thermal/`、`/proc/meminfo`

---

## 隐私政策

- **所有监控数据保存在设备本地** — 不上传系统指标
- **无统计分析、无追踪** — 仅在检查和下载更新时访问 GitHub
- **所有操作为只读** — OpenMonitor 不会修改你的系统

---

## 参与贡献

欢迎贡献！请在 [GitHub](https://github.com/1orz/OpenMonitor/issues) 上提交 Issue 和 Pull Request。

---

## 许可证

OpenMonitor 基于 [GNU 通用公共许可证 v3.0](LICENSE) 开源。

所用第三方库遵循各自的许可证，可在应用内 *设置 → 开源软件许可* 中查看。

---

<div align="center">

**由 Kotlin、Rust 和 Compose 驱动**

</div>
