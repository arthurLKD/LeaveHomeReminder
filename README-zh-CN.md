<img src="assets/icon/preview.png" width="96" alt="临行图标：打开的门和暖黄色出发箭头" />

# 临行 · Lingxing

**离开家时，提醒还没做完的事。**

原名“离家提醒 / LeaveHomeReminder”。**0.1.1** 更新名称和原创图标，保留原包名与本机数据格式。[下载可覆盖旧版的 APK](https://github.com/arthurLKD/LeaveHomeReminder/releases/tag/v0.1.1) · [CI 与签名说明](docs/CI.md) · [图标源文件](docs/ICON.md)。

一个 Android 本机待办提醒 App：家庭 Wi‑Fi 接入点变化提供离家线索，位置结果确认后展示离家清单。适合带饭、带物品等日常事项，无需账号或开发者服务器。

> **0.1.0 · 实验性首版。** 已通过构建、49 项 JVM 测试和 52 项 API 36 模拟器仪器测试；真实离家、HyperOS 后台、锁屏、提示音振动和耗电尚未完成实体手机验收。不是医疗级提醒工具，不能替代重要事项的可靠闹钟。

<p align="center">
  <img src="docs/verification/home.png" width="270" alt="离家提醒首页：未设置时明确显示监测不可用" />
  <img src="docs/verification/task-editor.png" width="270" alt="事项编辑：星期选择与多个时间窗口" />
</p>

## 能做什么

- **自动离家清单**：指定家庭 BSSID 与约 150 米地理围栏配合；Wi‑Fi 仍连家网时，忽略位置漂移造成的围栏退出。
- **事项独立排程**：启停、星期、多时间窗口、编辑与删除；每个窗口每天独立完成、独立过期。
- **单轮去重**：一次离家合并为一条通知；仍在外且有适用未完成事项时，约五分钟后最多再提醒一次。
- **隐私通知**：系统通知只显示通用文案，不包含事项名，也没有完成或忽略按钮；进入 App 后处理。
- **状态透明**：缺权限、无可用 Google Play 服务、通知不可用等情况明确显示原因，不把“配置已启用”当作“监测正常”。
- **本机保存**：无账号、分析统计、广告、云同步或导出；关闭系统云备份和设备迁移备份。

## 运行条件与限制

- Android 7.0 / API 24 及以上；当前 compile/target SDK 为 36。
- **需要可用 Google Play 服务（GMS）**，使用融合定位和地理围栏。它们不是本项目的开源组成部分，无 GMS 时监测整体不可用。
- 允许精确位置、后台位置、通知，并保持系统定位开启。不同 Android 版本的权限流程略有差异。
- 系统后台和电池限制需要用户自行配置。Android 休眠、厂商省电、强行停止、无线事件或位置误差都可能造成延迟或漏报；前台服务不能提供绝对保证。
- 当前只绑定**一个 BSSID**，不同频段、Mesh 节点或换路由器都可能有不同标识；不自动学习新接入点。

应用未声明 `INTERNET` 权限，也没有自行上传配置的接口；但 **GMS、系统网络定位和系统 Wi‑Fi 服务可能有各自的网络交互**。“本机保存”不等于整台手机完全离线。详见[隐私说明](docs/PRIVACY.md)。

## 开始使用

1. 从 [GitHub Releases](https://github.com/arthurLKD/LeaveHomeReminder/releases/tag/v0.1.1) 安装同证书签名的 Debug APK，或自行构建。不要使用 Actions 中临时签名的中间包覆盖旧版。仓库不含私钥、个人数据或生产签名配置；暂无应用商店发布。
2. 新建事项，选择星期及时间窗口。没有启用事项时不运行后台监测。
3. 在家连接要绑定的家庭 Wi‑Fi，点击“设置家庭网络”，授权精确位置并同时记录 BSSID 与位置。应用不读取 Wi‑Fi 密码。
4. 按首页提示授予后台位置和通知权限，允许系统后台运行。
5. 家庭 BSSID 和可靠在家位置连续稳定约两分钟后进入“已武装”。之后离家候选会等待位置确认，再通知。
6. 解锁打开清单，逐项完成或忽略本轮。窗口结束后失效，完成后当天不能撤销。

卸载或清除应用数据会丢失全部配置与完成记录，没有备份恢复功能。不要在保存有个人配置的手机上直接运行仪器测试；建议专用模拟器。

## 提醒规则，先看这几条

| 情况 | 行为 |
| --- | --- |
| 目标家庭 BSSID + 在家位置，连续稳定约 120 秒 | 武装下一次离家 |
| 已武装后家庭网络丢失，无线仍开启 | 请求/核对位置；确认在外才提醒，不额外等待 30 秒 |
| 位置仍在家 / 位置未知 | 不提醒 / 等待有效结果 |
| 仍连接家庭 BSSID，围栏报告退出 | Wi‑Fi 连接优先，忽略围栏信号 |
| Wi‑Fi 无线开关关闭 | 静默取消整轮，定位不补发；重新在家稳定后才恢复武装 |
| 没有连过指定家庭 Wi‑Fi 就出门 | 无法独立用围栏武装，这一轮可能不提醒 |
| 划掉通知或在 App 内忽略 | 本轮不再响，不代表事项已完成；下一轮仍可提醒 |
| 回家 / 系统重启 / 进程重建 | 结束旧轮；重新满足家庭网络与位置条件后武装，不补旧通知 |

**时间窗口的开始时间是建议值，不是最早触发时间。** 例如 `07:00–09:00` 在适用日的 `00:00 ≤ 当前时间 < 09:00` 都可随离家触发；`09:00` 起过期。早晚多个窗口可能在同一次早出门时一起出现，适合提前处理/准备的清单，不适合要求严格服用时点的药物流程。窗口不跨午夜；到了开始时间不会额外补发定时提醒。完整语义见[产品规格](docs/SPECIFICATION.md)。

## 从源码构建

已验证组合：**JDK 17 · Gradle 9.1.0 · AGP 9.0.1 · Kotlin/Compose 编译器插件 2.3.20 · SDK 36 · Build Tools 36.0.0**。使用项目自带 Gradle Wrapper，无需安装全局 Gradle。

将仓库导入 Android Studio，安装 SDK 36 并由 IDE 生成 `local.properties`。命令行也可按[构建说明](docs/BUILDING.md)设置 `ANDROID_HOME`：

```sh
python3 scripts/verify_source.py
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
python3 scripts/verify_results.py \
  --require TaskRulesTest --require MonitorStateMachineTest \
  app/build/test-results/testDebugUnitTest
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。Debug 签名由本地构建环境生成，不同机器的签名可能不同；不要为解决冲突直接卸载保存有数据的版本。

使用专用模拟器/测试设备执行仪器测试：

```sh
adb devices -l
./gradlew --no-daemon :app:connectedDebugAndroidTest
```

详细环境、APK 验证和 Release 签名边界见[BUILDING](docs/BUILDING.md)。构建依赖首次需要网络下载；这与运行时的应用网络权限是两回事。

## 验证状态

| 检查 | 首版记录 |
| --- | --- |
| JVM 单测 | 49 通过，0 失败/错误/跳过 |
| API 36 模拟器仪器测试 | 52 通过，0 失败/错误/跳过 |
| 源码静态门禁 / APK 门禁 | 17 项 / 4 项通过 |
| Android Lint | 0 errors，33 warnings，未隐藏警告 |
| 实际手机离家、HyperOS、锁屏、声振、耗电、重启恢复 | **未验证** |

这是首版实现的开发机记录，不是任意手机可用性的承诺，也不是已经运行的 GitHub Actions 状态。开源整理会在新副本上复跑相应门禁。测试覆盖、已知限制和人工验收清单见[ACCEPTANCE](docs/ACCEPTANCE.md)。

## 代码结构

```text
app/src/main/kotlin/com/openminis/leavehome/
├── data/       纯状态机、时间规则、本机存储、系统能力检测
├── monitor/    Wi-Fi 回调、定位/围栏、前台服务、通知
└── ui/         Compose 清单、家庭设置与权限引导
app/src/test/             JVM 业务规则回归
app/src/androidTest/      隔离存储、通知构建和首屏测试
scripts/                 源码、JUnit XML 与 APK 验收工具
```

纯 Kotlin reducer 负责决策，Android 平台层采集事实并执行副作用。详见[监测层说明](app/src/main/kotlin/com/openminis/leavehome/monitor/README.md)。

## 参与贡献

欢迎提交可复现的 bug 报告和小范围改进。请先阅读[CONTRIBUTING](CONTRIBUTING.md)；问题报告勿附真实 Wi‑Fi 标识、坐标、事项内容或密钥。安全问题请按[SECURITY](SECURITY.md)处理。

## 许可证与致谢

本项目自有代码使用 **[Apache License 2.0](LICENSE)**。沿用 Android Studio / Android Open Source Project 模板的文件保留原版权头；Gradle Wrapper 和其他依赖遵守各自许可证，GMS/SDK 等工具不随本仓库授权。详见 [NOTICE](NOTICE) 和[第三方说明](docs/THIRD_PARTY_NOTICES.md)。
