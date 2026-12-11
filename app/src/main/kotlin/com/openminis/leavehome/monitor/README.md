# monitor —— 离家提醒的平台监测层

本目录是 Android 平台的**监测实现层**（前台服务 / 广播 / Wi-Fi 与定位采集 / 通知）。
业务决策全部来自纯核心 `data/MonitorStateMachine.kt` 的 `MonitorReducer`，本层不修改其语义，
只负责“采集事实 + 执行副作用”。

```
monitor/
  MonitorForegroundService.kt   唯一前台服务（foregroundServiceType=location）
  WifiMonitor.kt                持有 Wi-Fi NetworkCallback 的 BSSID 判定器
  GeofenceSupport.kt            150m ENTER/EXIT 地理围栏注册（备用通道，带 epoch）
  GeofenceReceiver.kt           围栏回调校验与路由
  ReminderActionReceiver.kt     通知划掉（忽略本轮）/ 完成（写状态）
  MonitorBootReceiver.kt        开机 / 应用更新后的 best effort 恢复
  NotificationHelper.kt         常驻静默通知 + 单轮提醒（锁屏不泄露内容）
  MonitorIntents.kt             action / extra / 常量
  README.md                     本文件
```

## 状态流转

```
STOPPED ──启用任务+家庭档案+权限/GMS/通知齐备──> UNARMED
UNARMED ──家中 Wi-Fi(BSSID 命中)+位置 HOME──> STABILIZING（需连续 120s，单调时钟+新鲜定位）
STABILIZING ──满 120s──> ARMED（注册 150m 围栏）
ARMED ──离开家中 Wi-Fi 且位置 OUTSIDE──> ROUND_OPEN（单轮提醒 + 开轮快照）
ROUND_OPEN ──回家 / 关 Wi-Fi / 不可用──> 结束本轮
ROUND_OPEN ──约 5min 后仍在外且待办有效──> 最多追加响铃一次（不开始新轮）
ROUND_OPEN ──全部完成 / 窗口过期──> 撤去清单，等回家后才可重新武装
BLOCKED ──显式 MonitoringRestored（或核心判定网络身份恢复）──> UNARMED（重新稳定 2 分钟）
```

`ROUND_OPEN` 期间“忽略”只标记本轮，**不**清掉快照：完成入口仍然可用，也不会再重发。
回家 / 关 Wi-Fi / 进入 BLOCKED 会关闭轮次快照，但**保留完成记录**。

## 三态映射（Presence）

| 情况 | 结果 |
| --- | --- |
| 精度 > 150m、无精度、坐标非法 | UNKNOWN |
| 数据过期（默认 > 120s，单调时钟优先） | UNKNOWN |
| 距离 ≤ 半径 | HOME |
| 距离 > 半径 + 精度余量（≤50m） | OUTSIDE |
| 落在半径与“半径+精度”的模糊带 | UNKNOWN |
| 权限缺失 / 定位关闭 / 无 GMS | UNKNOWN |

`UNKNOWN` 永远不会被当成“不在家”：核心只会进入 `WAITING_FOR_LOCATION` 或保持不武装。

## 硬性平台限制（不要指望绕过）

1. **BSSID 脱敏**：Android 12+ 的 `getNetworkCapabilities()` 会把 BSSID 变成
   `02:00:00:00:00:00`。只有用 **`NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)` 这个带 flags 的
   构造器**注册的回调才能拿到真实值（`NetworkRequest.Builder.setIncludeLocationInfo()` 并不存在）。
   实现见 `WifiSnapshot.newWifiNetworkCallback()`；脱敏结果一律视为 `UNKNOWN`。
2. **不看 activeNetwork**：家里 Wi-Fi 可能没有外网、或被 VPN 顶成默认网络。
   判定只看“目标 BSSID 的网络身份”，遍历所有 `TRANSPORT_WIFI` 网络。
3. **不做主动 Wi-Fi 扫描**：`startScan` 有频率限制且高耗电，本层完全不用。
4. **没有精确闹钟**：5 分钟跟进只在进程存活时由 Handler 尽力触发，不申请
   `SCHEDULE_EXACT_ALARM`，**不承诺**精确 5 分钟。
5. **后台启动限制**：Android 12+ 从后台启动前台服务可能被拒绝。
   `start()/reconcile()` 捕获异常并写入可用性说明，不崩溃、也不假装在跑。
6. **强制停止**：用户“强行停止”后 `BOOT_COMPLETED` 不会再唤醒应用，只能等用户手动打开；
   本层不尝试绕过。
7. **系统杀进程**：服务声明 `START_STICKY`，重启时**不恢复 arm**（必须重新在家稳定 2 分钟），
   旧 epoch 的通知 / 围栏回调 / 轮次全部作废，**不补发旧提醒**。
8. **无 GMS 即不可用**：`MonitoringAccess.problems()` 明确返回“设备没有可用的 Google Play 服务”，
   监测进入 `BLOCKED`。

## 失败即明确不可用（禁止静默降级）

- **围栏注册失败 → `BLOCKED` + 清轮**，并置内部 `geofenceBlocked` 阻止自动无限重试；
  只有用户主动 `reconcile()/refresh()` 才允许重试一次。绝不降级成“只用 Wi-Fi 也算在跑”。
- 权限 / 定位开关 / 通知 / GMS / 家庭档案缺失 → `BLOCKED`，前台服务立即 `stopSelf()`，
  不留“正在运行”的假象。
- 没有启用任务 → 不启动前台服务（状态显示“未监测：没有启用的任务”，不是“运行中”）。
- `OccurrenceStore` 所有写入用 `commit()` 并核验返回值；失败时**不发任何通知**。
- 任务数据读不出来（`TaskStore.load()` 抛错）→ 视为硬性不可用，且不会误清有效提醒。

## 周期复核（60s）

不依赖事件到达，静默处理：权限/通知/定位开关/GMS 变化、任务增删改、窗口过期。
- 提醒内容变化 → 静默更新（不重复响铃）；全部完成/过期/任务被停用删除 → 静默撤通知并关轮。
- 条件恢复时走**显式 `MonitoringRestored`**（回到 UNARMED 重新稳定），
  不允许从 TARGET/HOME “偷渡”回 ARMED。

## 隐私

- 日志与通知中**不出现真实 BSSID、坐标**；锁屏只显示“有离家待办 / 打开清单查看”，
  不含任务名。
- 提醒通知唯一的内容跳转是 `PendingIntent.getActivity` → `MainActivity`；
  所有系统通知均不含完成/忽略按钮或事项名称；完成和忽略仅在解锁后的 App 内执行。
- 划掉通知 = 忽略本轮，`deleteIntent` 携带 epoch + round token，旧通知无法删掉新轮。

## 界面与声明

- `AndroidManifest.xml` 声明本目录的 service / receiver 和 location 前台服务权限。
- `ui/main/MainScreen.kt` 已接入家庭录入、权限引导、服务状态与当前轮清单。
- `data/MonitorStateMachine.kt` 采用原子 Observation 合并无线和位置证据；平台取位、无线回调和追加提示在发声前均重新核验实时条件。
- 最新验证记录见根目录 README 和 docs/ACCEPTANCE.md；真实离家触发仍待手机验证。
