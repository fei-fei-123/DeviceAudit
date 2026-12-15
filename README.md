# DeviceAudit — 安卓设备事件审计

单前台服务记录设备全事件时间轴，CSV 按天落盘。目的：以后任何"东西丢了/什么时候发生的"都不抓瞎，直接 grep 日志。

- minSdk 29（Android 10+），无 GMS 依赖（国产机可用）
- 编译：Android Studio 打开工程目录自动同步后直接 Run；或命令行**分两步**（PS 5.1 不支持 && 连接符）：
  - PowerShell：`gradle wrapper --gradle-version 8.7`，然后 `\.gradlew.bat assembleDebug`
  - cmd：`gradle wrapper --gradle-version 8.7 && gradlew.bat assembleDebug`
  - 前提：JDK 17（AGP 8.x 硬要求，`java -version` 确认）；首次跑 gradlew 会下载 Gradle 8.7 发行包
- 产物：`app/build/outputs/apk/debug/app-debug.apk`

## 安装后必做的 5 步授权

| 步骤 | 操作 | 不做的后果 |
|---|---|---|
| 1 | APP 内点「申请权限并启动服务」（通知/附近设备/定位弹窗全给） | 蓝牙记录没有设备名、SSID 是 unknown |
| 2 | 点「使用情况访问」→ 找到本 APP → 打开开关 | 记不到音乐 APP 启动时刻 |
| 3 | 点「应用详情」→ 位置权限 → 设为**始终允许** | 后台拿不到定位，时间线残缺 |
| 4 | 点「电池优化豁免」→ 允许 | 系统杀后台，日志断档 |
| 5 | （小米/华为等）设置里开「自启动」，省电策略改「无限制」 | 同上 |

开机自启已内置（BOOT_COMPLETED），重启手机后服务自动拉起。

## 事件类型与用途对照

| 事件 | 含义 | 回答什么问题 |
|---|---|---|
| `BT_ACL_CONNECTED / DISCONNECTED` | 蓝牙物理链路连/断（开关盖、进出范围） | **戴上/摘下耳机的精确时刻（T1）** |
| `BT_A2DP_CONNECTED / DISCONNECTED` | 媒体音频真正开始/停止出声 | 确认 T1（比 ACL 更接近"开始听歌"） |
| `BT_HFP_*` | 通话音频 profile | 打电话用了耳机 |
| `BT_PROFILE_SNAPSHOT` | 服务启动时已连接的音频设备 | 解释日志起点的状态 |
| `BT_ADAPTER_ON / OFF` | 手机蓝牙开关 | 区分"断连"与"手动关蓝牙" |
| `WIFI_AVAILABLE / WIFI_LOST` | WiFi 链路接通/丢失 | **离家时刻（T2）**；注意 onLost 有数秒~十几秒延迟 |
| `WIFI_SSID`（含 bssid） | 连上哪个热点/哪个 AP | 区分家/公司 WiFi；BSSID 可到楼层级 |
| `WIFI_ENABLED / DISABLED` | WiFi 开关 | 排噪 |
| `USAGE_RESUMED` | 白名单 APP（音乐）切到前台 | T1 旁证：启动音乐 APP 的时刻 |
| `SIG_MOTION` | 显著运动（步行/骑行启动） | **出门第一信号**，比 WIFI_LOST 更早 |
| `LOC active / passive` | 主动低频定位 / 被动蹭定位 | 自建时间线，不依赖 Google 时间线 |
| `POWER_CONNECTED / DISCONNECTED` | 插/拔充电器（含当时电量） | 作息锚点（早上拔充电器≈出门准备） |
| `SCREEN_UNLOCK` | 解锁屏幕（可关：AuditService.LOG_SCREEN_UNLOCK=false） | 作息锚点 |
| `BOOT / SHUTDOWN` | 开机/关机 | 解释日志断档 |
| `SERVICE / SERVICE_WARNING` | 服务自身启停与告警 | 排查服务是否被杀 |

## 日志格式与位置

```
ts_local,epoch_ms,type,subject,detail
2026-12-15 08:12:33.412,1799999533412,BT_ACL_CONNECTED,A4:90:CE:1C:28:29,"MINI 60 HE PRO-1"
2026-12-15 08:14:51.088,1799999691088,WIFI_LOST,8,
2026-12-15 08:14:52.300,1799999692300,SIG_MOTION,movement,
2026-12-15 08:15:03.771,1799999703771,LOC,active,"31.234567,121.456789 acc=18m"
```

文件在 `Android/data/com.fei.deviceaudit/files/audit_logs/audit_YYYY-MM-DD.csv`（保留 30 天自动清理）。
拷出方式：USB 连电脑文件管理器，或 APP 内「分享今天的日志」。

## 典型排查问法

```bash
# T1：耳机什么时候从仓里取出来的
grep BT_ACL_CONNECTED audit_2026-12-15.csv
# T2：什么时候离开家 WiFi
grep -E "WIFI_LOST|SIG_MOTION" audit_2026-12-15.csv
# 出门全程回放
grep -E "LOC|WIFI_SSID|POWER" audit_2026-12-15.csv
```

## 已知限制（诚实清单）

1. **onLost 延迟**：离开 WiFi 覆盖后系统重试数秒~十几秒才报 WIFI_LOST，T2 略晚于物理出门；用 SIG_MOTION/LOC 补正。
2. **开机自启 + 后台定位**：Android 14 对从 BOOT_COMPLETED 拉起 location 类型前台服务有限制，失败会在日志记 `SERVICE_WARNING boot-start`，打开一次 APP 即恢复。
3. **充电仓本身仍不可追踪**：无电无蓝牙无 API，本 APP 记录的是手机侧事件。仓的追踪靠 tag（AirTag/Chipolo ONE Point 等）。
4. **主动定位频率**：10 分钟/100 米阈值，是时间线精度不是轨迹精度；被动定位随其他 APP 触发，密度不定。
5. **没纳入的审计源**（评估过，不值得）：来去电记录（隐私敏感、运营商有记录）、蓝牙耳机仓电量（无公开 API）、计步（与 SIG_MOTION/LOC 重叠）。

## 调整监控的 APP

`UsageWatcher.TARGETS` 加/删包名即可（地图、微信、支付 APP 都能加）。

## License

[MIT](LICENSE) © 2026 Fei
