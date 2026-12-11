# GitHub CI 与 0.1.1 发布

0.1.1 应用名为“临行”，包名保持 `com.openminis.leavehome`，`versionCode=2`。本次只更换品牌资源、显示名称并新增 CI，不更改事项存储、家庭设置或提醒规则。

## 工作流

入口：`.github/workflows/android-build.yml`。推送 `release/**` 分支触发一次构建；main、tag、合并 PR 不再次构建，避免重复消耗 CI。`workflow_dispatch` 只作必要的手动恢复，不与同次 push 同时触发。

Ubuntu 24.04 runner 使用 JDK 17、Wrapper Gradle 9.1.0、SDK 36、Build Tools 36.0.0。SDK 由工作流显式安装：从 Google 固定下载 cmdline-tools 24.0（archive 17093898），校验官方 SHA-1 与大小，安装到 runner 临时目录并导出 ANDROID_HOME / ANDROID_SDK_ROOT，不假设 runner 的 PATH 预置 sdkmanager。

首轮 CI 在 `command -v sdkmanager` 处退出，未进入构建；工作流已按此方式修复。后续仍坚持每次提交只触发一次 run：

1. 源码 17 项门禁、品牌与版本校验。
2. `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug`；无需仿真器/NDK。
3. 确认 `TaskRulesTest` 17 和 `MonitorStateMachineTest` 32 项全部执行且 0 失败/错误/跳过。
4. ZIP CRC、签名、包名、SDK、无 INTERNET、名称“临行”、版本 0.1.1(2)、APK 内 adaptive/monochrome 检查。
5. 上传 CI APK、SHA256SUMS、包含精确 commit/run_id 的 `CI_METADATA.json`；测试/Lint 报告在失败时也尽力保存，保留 14 天。

job 总超时 30 分钟，构建步骤 20 分钟；只申请 `contents:read`，不读取私钥或 GitHub Repository Secrets，不在 CI 中自动发布。缓存由官方 Gradle action 管理。

## 签名边界与最终安装包

GitHub 临时 runner 自动生成的 Debug 证书与 0.1.0 不同。因此 Actions artifact **是构建中间产物**，不能直接覆盖旧版安装；最终安装包从 GitHub Releases 获取。

维护者将 CI 产物与 commit/哈希核对后，下载至保存原 Debug keystore 的受控本机，使用原证书执行 `zipalign` → `apksigner sign`。私钥不离开该机器，也不进入仓库、artifact、环境变量示例或 GitHub Secrets。

本地最终门禁：

- `apksigner verify --verbose --print-certs` 成功；证书 SHA-256 与 v0.1.0 相同。
- `zipalign -c -P 16 4`、ZIP CRC、包名、名称、versionName/versionCode 和 adaptive/monochrome 校验。
- 与原 CI APK 对比，每个 ZIP entry 解压后字节一致（仅允许 `META-INF` 内签名条目变化），确保重新签名没有重编译或篡改内容。
- 上传 Release `v0.1.1` 的 APK 与 SHA256SUMS，并下载回读确认哈希一致；发布说明给出 CI run 与精确源码 commit。

没有私钥时不生成一个新签名冒充升级包；不通过卸载旧版绕过签名冲突。当前仍采用 Debug 签名的实验性发布，未建立生产签名或商店发布体系。

## 本地复查命令

```sh
python3 scripts/verify_source.py
python3 scripts/verify_branding.py
python3 assets/icon/generate.py --check
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
python3 scripts/verify_results.py app/build/test-results/testDebugUnitTest
python3 scripts/verify_apk.py --strict app/build/outputs/apk/debug/app-debug.apk
python3 scripts/verify_branding.py --apk app/build/outputs/apk/debug/app-debug.apk \
  --build-tools "$ANDROID_HOME/build-tools/36.0.0"
```

CI 不覆盖真实离家、厂商后台限制、锁屏声音振动与耗电测试，详见 [ACCEPTANCE](ACCEPTANCE.md)。
