[English] README · [中文](README-zh-CN.md)

# 贡献指南

感谢帮助改进离家提醒。请优先提交可复现的问题和可独立审阅的小范围修改。

## 开始之前

- 阅读 [README](README.md)、[产品规格](docs/SPECIFICATION.md)和[构建说明](docs/BUILDING.md)。
- 目前是实验性首版。不要把未经真机验证的定位、HyperOS 后台或通知行为写成已通过。
- 需求和实现分开：改变触发、窗口或忽略规则时，先说明旧行为、期望新行为和兼容影响。

## 提交问题

提供 Android/API 版本、厂商系统版本、App 版本、权限和前台服务状态，以及最小复现步骤。描述预期行为与实际行为；后台定位场景请注明“未触发”“触发太晚”或“重复触发”。

不要附真实 BSSID/SSID、家位置、坐标、事项名称、账号、证书私钥或令牌。截图先隐藏事项内容和设备信息；日志先脱敏。安全问题参见 [SECURITY](SECURITY.md)。

## 修改代码

1. 从当前默认分支建立功能分支，保持一个 PR 聚焦一件事。
2. 业务判断放在纯 Kotlin reducer/时间规则，平台层负责采集事件和执行副作用。
3. 保持 `HOME / OUTSIDE / UNKNOWN` 与无线三态边界；未知数据不能偷偷转换成离家。
4. 涉及轮次、窗口、位置证据或通知的修改，应添加有意义的回归测试。
5. 不新增遥测、云同步、权限或 GMS 替代方案而不说明产品和隐私影响。
6. 保留现有版权头；新增自有源文件可使用 `SPDX-License-Identifier: Apache-2.0`。

## 提交前验证

```sh
python3 scripts/verify_source.py
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
python3 scripts/verify_results.py \
  --require TaskRulesTest --require MonitorStateMachineTest \
  app/build/test-results/testDebugUnitTest
git diff --check
```

涉及真实 SharedPreferences 或通知构建时，在**专用模拟器**运行 `connectedDebugAndroidTest`。不要为了签名冲突卸载存有个人数据的 App，也不要在个人使用设备上运行可能启动实际监测的首屏测试。

PR 描述请写：解决什么问题、用户可见变化、实际跑过的验证，以及仍未验证的设备场景。不要提交 SDK/JDK、`local.properties`、构建缓存、APK、keystore、日志或真实家庭配置。

本项目目前没有受资助的响应时限或长期兼容承诺。提交贡献表示你有权以本项目 Apache-2.0 条款提供相关代码；第三方代码请注明来源和许可证。
