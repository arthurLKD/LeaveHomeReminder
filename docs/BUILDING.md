# 临行 · 跨机器构建与验收

0.1.1 的 GitHub CI、同证书重新签名与升级安装流程见 [CI](CI.md)；图标复现见 [ICON](ICON.md)。

本文件面向“在一台新机器上把这个仓库跑起来”的读者。全部命令都在工程根目录执行，
不依赖任何特定机器、内网或私有脚本。

## 1. 工具版本（已验证组合，请勿随意升级）

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | **17** | Gradle 9.1.0 与 AGP 9.0.1 的已验证组合；`jvmToolchain(17)` 已固定 |
| Android SDK Platform | **android-36** | `compileSdk` / `targetSdk` = 36 |
| Android SDK Build-Tools | **36.0.0** | 脚本固定使用该版本；`minSdk` = 24 |
| Gradle | **9.1.0** | 由 `gradle/wrapper` 固定（含 `distributionSha256Sum`） |
| Android Gradle Plugin | **9.0.1** | `gradle/libs.versions.toml` |
| Kotlin | **2.3.20** | 含 Compose 编译器插件 |
| Compose BOM | 2026.03.01 | 见 `gradle/libs.versions.toml` |

版本号只在一处维护：`gradle/libs.versions.toml`。`scripts/verify_source.py` 会校验
`compileSdk=36`、`minSdk=24`、`targetSdk=36`、AGP 9.0.1、JVM 17 与 desugaring 是否一致。

## 2. 安装 SDK 与 JDK

JDK 17：

- macOS：`brew install openjdk@17`，然后按提示设置 `JAVA_HOME`。
- Debian/Ubuntu：`sudo apt install openjdk-17-jdk`。
- Windows：安装 Temurin 17，并在“系统属性 → 环境变量”里设 `JAVA_HOME`。

Android SDK（任选一种）：

- **Android Studio**（推荐）：安装后在 SDK Manager 勾选 *Android 16 (API 36)*
  与 *Android SDK Build-Tools 36.0.0*，SDK 路径记下来（macOS 默认 `~/Library/Android/sdk`）。
- **命令行工具**：下载 `commandlinetools` 后用 `sdkmanager` 安装：

  ```sh
  sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"
  ```

`platform-tools` 提供 `adb`（只有跑仪器测试或冒烟安装时才需要）。

## 3. 告诉构建“SDK 在哪”

脚本按以下顺序解析（先命中先用，越靠前越优先）：

1. `--sdk <dir>` 命令行参数
2. 环境变量 `ANDROID_HOME`
3. 环境变量 `ANDROID_SDK_ROOT`
4. `local.properties` 里的 `sdk.dir`（**只按文本读取一个键，不 source、不执行该文件**）
5. 常见安装位置（`~/Android/Sdk`、`~/Library/Android/sdk`、`/usr/local/lib/android/sdk`、`/opt/android-sdk`），仅用于提示

因此最省事的做法是只设环境变量：

```sh
export ANDROID_HOME="$HOME/Android/Sdk"     # 换成你自己的路径
export PATH="$ANDROID_HOME/platform-tools:$PATH"
```

也可以复制 `local.properties.template` 为 `local.properties` 并填 `sdk.dir=`；
该文件已被 `.gitignore` 排除，**不要提交**。模板本身不含任何真实路径。

build-tools 固定 36.0.0：`--build-tools` 既接受版本号（`36.0.0`）也接受目录
（`$ANDROID_HOME/build-tools/36.0.0`）。找不到 36.0.0 时脚本**明确失败并列出已安装版本**，
不会静默换用别的 build-tools。

## 4. 构建与自测

先看计划（默认不执行任何命令）：

```sh
sh scripts/build_and_test.sh --help
sh scripts/build_and_test.sh
```

真正执行：

```sh
sh scripts/build_and_test.sh --execute
```

它会依次做：源码静态门禁 → JVM 单测 → 单测结果门禁 → 组装 debug APK → APK 产物门禁。
任何一步失败立即停止并以非零码退出；缺报告、缺工具、缺设备都算失败（或按下面规则显式 SKIP）。

常用开关：

```sh
sh scripts/build_and_test.sh --execute --lint              # 追加 :app:lintDebug
sh scripts/build_and_test.sh --execute --strict            # SKIP 也判失败（CI 建议）
sh scripts/build_and_test.sh --execute --release           # 组装 release 变体（见第 7 节）
sh scripts/build_and_test.sh --execute --build-tools 36.0.0
sh scripts/build_and_test.sh --execute --sdk /path/to/sdk
```

只跑单项也可以：

```sh
python3 scripts/verify_source.py                       # 离线静态门禁
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug
python3 scripts/verify_results.py app/build/test-results/testDebugUnitTest
python3 scripts/verify_apk.py app/build/outputs/apk/debug/app-debug.apk
```

`verify_results.py` 的默认必需测试类是 `TaskRulesTest` 与 `MonitorStateMachineTest`；
报告不存在、必需类空跑、出现 failure/error/skipped 都判失败。

## 5. 仪器测试（需要设备）

仪器测试**只在显式 `--instrumented` 时运行**，且必须给出设备序列号——
脚本不会替你挑设备，避免误跑在别人的机器/模拟器上：

```sh
adb devices                      # 确认序列号，例如 emulator-5554 或 R58M12ABCDE
sh scripts/build_and_test.sh --execute --instrumented --device emulator-5554
```

它会执行 `connectedDebugAndroidTest`，然后要求以下 6 个仪器测试类都有非空且全绿的报告：

`TaskStoreInstrumentedTest`、`HomeProfileStoreInstrumentedTest`、
`OccurrenceStoreInstrumentedTest`、`NotificationPrivacyInstrumentedTest`、
`WifiSnapshotContractInstrumentedTest`、`MainActivityStartupTest`。

只装包做一次冷启动冒烟：

```sh
sh scripts/build_and_test.sh --execute --smoke --device emulator-5554
```

## 6. 采集验收证据

`capture_verification.py` 把本机实际存在的证据汇总成 JSON，缺失项记 `missing`/`unknown`，
**不会编造成功**，也不会写死某台机器的日志名：

```sh
# 全部自动发现（Gradle 日志、am start -W 报告、JUnit XML、lint、APK）
python3 scripts/capture_verification.py

# 显式指定输入（推荐，便于 CI）
python3 scripts/capture_verification.py \
  --build-log build.log \
  --launch-report launch.txt \
  --jvm-results app/build/test-results/testDebugUnitTest \
  --instrumented-results app/build/outputs/androidTest-results/connected \
  --output app/build/reports/verification/evidence.json
```

默认输出到 `app/build/reports/verification/evidence.json`（`build/` 已被 `.gitignore` 排除）。
文本摘录会脱敏：MAC/BSSID、坐标、家目录与绝对路径、疑似口令都会被替换。
构建环境默认**不采集**；需要写标签时用 `--environment-label "Ubuntu 24.04 / SDK 36"`。

## 7. release 签名

仓库里**没有任何密钥**，也不提供预签名的 release 包。要出 release 包，请自行准备 keystore，
并通过不被版本库跟踪的方式提供（例如用户级 `~/.gradle/gradle.properties`、环境变量或 CI secret）：

```properties
# ~/.gradle/gradle.properties（不要提交，键名随你的实现）
<YOUR_STORE_FILE>=/absolute/path/to/your.jks
<YOUR_STORE_PASSWORD>=***
<YOUR_KEY_ALIAS>=***
<YOUR_KEY_PASSWORD>=***
```

然后在**你自己的** `app/build.gradle.kts` 或 gradle init 脚本里读取这些键、生成
`signingConfigs.release`（本仓库刻意不硬编码任何口令、别名或路径，也没有伪造成已配置的签名）。
未配置签名时 `--release` 只会产出未签名包，`verify_apk.py` 会因签名校验失败判 FAIL ——
这是预期行为，说明该产物不能用于发布。

## 8. 网络与依赖

- **App 本身没有 `INTERNET` 权限**，不自行发起网络请求；`verify_source.py` 与 `verify_apk.py` 会检查权限。但 GMS、系统定位与 Wi-Fi 服务可能按各自条款联网，不能理解为整台设备完全离线，详见 [PRIVACY](PRIVACY.md)。
- **构建时需要网络**：Gradle 发行版、AGP/Kotlin/AndroidX/Compose 依赖、desugaring 库都要从
  Maven Central / Google Maven 下载。首次构建请预留时间与磁盘（Gradle 缓存通常数百 MB）。
- 依赖版本都固定在 `gradle/libs.versions.toml` 与 wrapper 的 `distributionSha256Sum` 中，
  没有动态版本、没有额外下载脚本。离线机器可用本地 Maven 镜像预置缓存，但仓库不附带镜像配置。
- **GMS / Google Play Services**：App 使用 `play-services-location` 的融合定位与 Geofencing。
  该依赖来自 Google Maven，属于第三方私有服务（需要设备上有 GMS 才能工作），
  不属于本项目开源代码；没有 GMS 的设备上 App 会明确显示“不可用”，不会伪造定位结果。

## 9. 用 Android Studio 打开

1. *File → Open*，选择本仓库根目录（含 `settings.gradle.kts` 的那一层）。
2. Gradle JDK 选 17（*Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK*）。
3. 首次同步会下载 Gradle 9.1.0 与依赖；同步完成后 `app` 配置即为 `debug`。
4. 直接 *Run* 到设备即可；Android Studio 会自己生成 `local.properties`，无需手动创建。

## 10. 已知限制

- 本仓库的 macOS/Windows 说明未逐条实测；脚本本身是 POSIX sh，Linux/macOS 可直接运行，
  Windows 建议在 WSL 或 Git Bash 中运行。
- `verify_source.py` 的文档检查针对 `docs/ACCEPTANCE.md`；改动验收范围时请同步更新该文件。
- 真机行为（物理离家检测、HyperOS 后台限制、锁屏提示、耗电）无法由脚本验证，
  见 `docs/ACCEPTANCE.md` 的“未测”一节。
