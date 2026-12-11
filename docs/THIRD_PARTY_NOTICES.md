# 来源、许可证与外部要求

## 自有代码

LeaveHomeReminder 自有代码与文档使用根目录 [Apache License 2.0](../LICENSE)。除明确包含的第三方文件外，本授权不授予 Google、Android、Gradle 或其他项目的商标权，也不重新授权外部 SDK/服务。

## 工程模板与构建工具

| 组成 | 来源/处理 |
| --- | --- |
| Compose 主题与工程骨架 | 以 Android Studio 的 Empty Activity (Compose) 模板为起点；有 Android Open Source Project 版权头的文件保留原头与 Apache-2.0 条款 |
| 启动器图标 | 0.1.0 使用 Android 模板素材；0.1.1 起完整替换为本项目原创“开门出发”图标，Apache-2.0，源文件与复现方式见 [ICON](ICON.md) |
| Gradle Wrapper | Gradle 项目提供的 wrapper 脚本与 JAR，遵守其 Apache-2.0 条款。本仓库 `gradle-wrapper.jar` 已被替换为官方 v9.1.0 构建（SHA-256 `76805e32…493f3`，与 services.gradle.org 校验值一致），发行 ZIP 同样固定 SHA-256 |
| Android SDK / Build Tools / Emulator | 外部构建/测试要求，不包含在仓库源码许可中；由开发者通过官方渠道安装并接受相应许可 |

## 运行与测试依赖

精确坐标见 [gradle/libs.versions.toml](../gradle/libs.versions.toml) 与 [app/build.gradle.kts](../app/build.gradle.kts)。以下是组件分类，不替代对应 artifact 附带的许可证和服务条款。

- AndroidX / Jetpack Compose：Android Open Source Project 生态，相关库通常使用 Apache-2.0；以各 artifact 为准。
- Kotlin 与 kotlinx.coroutines：Kotlin 项目，相关组件通常使用 Apache-2.0；以对应版本为准。
- JUnit 4：遵守 JUnit 4 的 Eclipse Public License 1.0。
- Google Play services Location：**外部 Google 组件与服务，不作为本项目自有开源代码授权**。使用条件、可分发范围和隐私处理以 Google 的适用条款、SDK 文件与设备设置为准。

本仓库不附带 Android SDK、GMS 安装包或签名私钥。不把应用依赖 GMS 的事实隐藏为“纯 AOSP、完全离线”。

## 官方参考

- Apache License 2.0：https://www.apache.org/licenses/LICENSE-2.0
- Android Open Source Project 许可说明：https://source.android.com/docs/setup/about/licenses
- Android SDK 条款：https://developer.android.com/studio/terms
- Google Play services 开发者说明：https://developers.google.com/android/guides/overview
- Gradle 许可：https://github.com/gradle/gradle/blob/master/LICENSE
- JUnit 4 许可：https://github.com/junit-team/junit4/blob/main/LICENSE-junit.txt

新增或复制第三方代码时，请保留其原始版权和许可，并更新本文件。不要仅因依赖能从 Maven 下载就推断其许可证与本仓库相同。
