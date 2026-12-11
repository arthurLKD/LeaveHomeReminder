# 验收范围与验证记录

## 0.1.1 临行：本次验证范围

本次变更为显示名、原创图标和 CI，业务规则与本机数据结构不变。新增 `scripts/verify_branding.py` 检查名称/版本/页面标题与 APK 内实际 adaptive/monochrome 图标；CI 对 49 项 JVM、构建、Lint 和 APK 执行门禁，详见 [CI](CI.md)。最终安装包在受控本机用原证书重新签名，并对比 CI APK 的全部解压 payload，只有 META-INF 签名条目允许不同。

以下“首版记录”和截图属于 0.1.0，不能视为 0.1.1 仪器/实体手机测试。新版本 CI 链接、结果和最终 APK 哈希以 `v0.1.1` Release 附件 `BUILD_INFO.json`、`SHA256SUMS` 为准；没有成功记录时不视作通过。

包名 `com.openminis.leavehome`；compile/target SDK 36，min SDK 24。构建方法见 [BUILDING](BUILDING.md)。

## 已执行记录与证据归属

首版实现于 2026-12-11 在 Linux x86_64 开发机与 API 36 模拟器执行：

| 检查 | 首版结果 |
| --- | --- |
| `:app:assembleDebug`、`:app:testDebugUnitTest`、`:app:lintDebug`、`:app:connectedDebugAndroidTest` | 同一源码版本 BUILD SUCCESSFUL |
| JVM 用例 | 49 passed，0 failures/errors/skipped |
| 仪器用例 | 52 passed，0 failures/errors/skipped |
| Android Lint | 0 errors，33 warnings |
| 源码门禁 / APK 签名和完整性门禁 | 17 / 4 项通过 |

该记录属于首版应用源码的开发机验收，**不是 GitHub Actions 已执行状态，也不是实体手机通过证明**。公开仓库中的脱敏证据见 [docs/verification](verification/README.md)；原始日志不公开，避免传播机器路径或设备数据。源码整理后的门禁另行复查；文档、脚本或许可证变化不自动代表重新测过全部设备场景。

没有报告、必需测试类为空、有失败/错误/跳过，都不能当作通过。复现可执行：

```sh
python3 scripts/verify_source.py
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
python3 scripts/verify_results.py \
  --require TaskRulesTest --require MonitorStateMachineTest \
  app/build/test-results/testDebugUnitTest
python3 scripts/verify_apk.py --strict app/build/outputs/apk/debug/app-debug.apk
```

在**专用模拟器或没有个人配置的测试设备**上执行：

```sh
./gradlew --no-daemon :app:connectedDebugAndroidTest
python3 scripts/verify_results.py \
  --require TaskStoreInstrumentedTest \
  --require HomeProfileStoreInstrumentedTest \
  --require OccurrenceStoreInstrumentedTest \
  --require NotificationPrivacyInstrumentedTest \
  --require WifiSnapshotContractInstrumentedTest \
  --require MainActivityStartupTest \
  app/build/outputs/androidTest-results/connected
```

`verify_apk.py` 需要 SDK Build Tools，路径从 `--build-tools` 或环境中定位，详情见 `--help`。`--strict` 时缺工具不允许悄悄算通过。

## 自动化覆盖

- `TaskRulesTest`（17）：严格 HH:mm、星期、多窗口独立、当天零点起至 end 前有效、跨午夜拒绝。
- `MonitorStateMachineTest`（32）：两分钟稳定期、位置未知等待、无线关闭撤轮、重复信号、忽略/完成、单次追加、恢复重新武装、原子网络与位置观测。
- `TaskStoreInstrumentedTest`（10）：SharedPreferences 往返、校验、损坏读取失败、保存替换。
- `HomeProfileStoreInstrumentedTest`（9）：家庭配置往返、标识归一化、缺失/损坏字段处理。
- `OccurrenceStoreInstrumentedTest`（17）：未触发不可完成、完成锁、忽略不移除入口、窗口过期、外出新增不补发、编辑/停用/删除剔除旧轮、非法数据失败关闭。
- `NotificationPrivacyInstrumentedTest`（6）：只构建不发送；无事项名、无完成按钮、仅打开 App、点击不等同忽略、静默刷新。
- `WifiSnapshotContractInstrumentedTest`（7）：脱敏 BSSID 与无线开关三态映射，不操作真实 Wi-Fi。
- `MainActivityStartupTest`（3）：Activity/Compose 挂载，未就绪时不发提醒、不改家庭配置。

存储测试使用 `IsolatedPrefsContext`，数据重定向到 `test_iso_` 文件，测试后清理。只使用虚构记录，不读真实家庭配置。首屏测试会启动真实 Activity；已配置个人数据的设备不适合作为测试目标。

## 未测与平台边界

以下尚未在实体手机验收：

1. 真实家庭网络录入、双频/Mesh 对单 BSSID 的影响，以及离家时延和漏报率。
2. HyperOS/其他厂商系统锁屏、省电、后台冻结对前台服务和 Wi-Fi 回调的影响。
3. 手动关闭 Wi-Fi、飞行模式和广播乱序的端到端表现。
4. 实际系统锁屏通知、声音/振动、静音/免打扰与用户修改渠道设置。
5. 回家两分钟武装、约五分钟追加、重启/更新恢复与 24 小时耗电。
6. 无 GMS 时的完整设备行为：源码会判定不可用，不能据此宣称定位备用功能正常。

应用自身无 INTERNET 权限不代表 GMS 或系统定位完全离线。无有效 GMS/位置/后台位置/通知条件时，监测整体不可用，不静默当成“仅 Wi-Fi 也正常”。

## 警告取舍

0.1.0 的 33 条 Lint 警告主要为工具链/依赖升级提示、KTX 风格建议和同步 SharedPreferences 写入建议。版本保持已验证组合；关键写入需要检查 `commit()` 结果，不以无法返回结果的 `apply()` 替代。权限竞态错误已经修复，不通过关闭 Lint 掩盖。

历史模拟器曾出现 System UI 等待弹窗，未被当作有效首屏证据。README 仅展示后续无弹窗的首屏与编辑截图；不能从截图推出真实离家可靠性。

## 开源整理复跑（独立目录）

在开发机的一个独立源码副本（`local.properties` 与构建缓存均不公开）使用相同的 JDK 17 / SDK 36 / Gradle 9.1.0 组合执行：

- `:app:testDebugUnitTest`：49 passed（32 + 17），0 failed/error/skipped；`verify_results.py` GATE PASS。
- `:app:assembleDebug`：BUILD SUCCESSFUL；APK 13,633,927 字节，SHA-256 `7f2ba98b…`。
- `:app:lintDebug`：0 errors，33 warnings（`app/build/reports/lint-results-debug.txt` 末行）。
- `verify_apk.py`：ZIP/标识/无 INTERNET/签名 4 项 PASS；签名证书为本地 Android Debug 证书。

合并后清单与主清单均**无 `INTERNET` 权限**；隐式网络状态权限来自系统/依赖，不等于 App 自行上传。

本段记录由整理后的公开源码复跑得出；仪器测试 52 项仍是首版源码在 API 36 模拟器的历史记录，未在公开副本重跑。真实手机场景仍未验证。
