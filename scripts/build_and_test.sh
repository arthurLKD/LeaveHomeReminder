#!/bin/sh
# 离家提醒 · 跨机器构建/验收流水线
#
# 设计原则
#   * 默认【只打印】解析后的命令，不执行任何 Gradle/设备操作；加 --execute 才真正跑。
#   * 不写死任何机器路径：SDK 由 --sdk > $ANDROID_HOME > $ANDROID_SDK_ROOT >
#     local.properties 的 sdk.dir（只读解析，不执行文件）> 常见安装位置 解析。
#   * build-tools 固定 36.0.0：--build-tools 可给目录或版本号，优先于环境变量。
#   * 缺工具/缺设备/缺报告一律明确失败或明确 SKIP，不会伪通过。
#   * 仪器测试只在显式 --instrumented 时执行；没指定设备就报错，绝不默默跑默认设备。
#   * 纯 POSIX sh（dash/ash/busybox 均可），不依赖 bash 数组/[[ ]]。
#
# 用法
#   sh scripts/build_and_test.sh --help
#   sh scripts/build_and_test.sh                      # 打印计划
#   sh scripts/build_and_test.sh --build-tools 36.0.0 # 指定 build-tools（仍是打印）
#   sh scripts/build_and_test.sh --execute            # 真正构建 + JVM 单测 + APK 门禁
#   sh scripts/build_and_test.sh --execute --instrumented --device emulator-5554
#
# 选项
#   --execute            真正执行；缺省只打印
#   --instrumented       追加 connectedDebugAndroidTest + 仪器结果门禁（需 --device）
#   --device SERIAL      目标设备序列号（设置 ANDROID_SERIAL，只作用于本脚本的 adb/gradle）
#   --build-tools PATH|VER   build-tools 目录或版本号，默认 36.0.0
#   --sdk DIR            显式 Android SDK 根目录（优先于环境变量与 local.properties）
#   --lint               额外执行 :app:lintDebug
#   --smoke              构建后执行 adb install + am start -W（需 --device）
#   --release            构建 release 变体（需要自备签名配置，脚本不提供任何密钥）
#   --clean              先执行 ./gradlew clean
#   --no-source-gate     跳过 verify_source.py（不推荐；仅用于定位构建问题）
#   --allow-missing-tools  APK 门禁缺 aapt/apksigner 时降级为 SKIP 而不是 FAIL
#   --strict             把 SKIP 也视为失败（CI 建议开启）
#   -h, --help           显示本帮助
#
# 环境要求
#   * JDK 17（Gradle 9.1.0 + AGP 9.0.1 + Kotlin 2.3.20 的已验证组合）
#   * Android SDK：platforms;android-36、build-tools;36.0.0
#   * 首次构建需要网络下载 Gradle 发行版与依赖（App 本身无 INTERNET 权限）
#   * 仪器测试/冒烟需要一台 API 24+ 的真机或模拟器（adb devices 可见）

set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"

BUILD_TOOLS_ARG=""
SDK_ARG=""
EXECUTE=0
INSTRUMENTED=0
DEVICE=""
DO_LINT=0
DO_SMOKE=0
RELEASE=0
CLEAN=0
SOURCE_GATE=1
ALLOW_MISSING=0
STRICT=""

usage() { sed -n '2,39p' "$0" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --execute) EXECUTE=1 ;;
    --instrumented) INSTRUMENTED=1 ;;
    --device) shift; [ $# -gt 0 ] || { echo "--device 缺少参数" >&2; exit 2; }; DEVICE=$1 ;;
    --build-tools) shift; [ $# -gt 0 ] || { echo "--build-tools 缺少参数" >&2; exit 2; }; BUILD_TOOLS_ARG=$1 ;;
    --sdk) shift; [ $# -gt 0 ] || { echo "--sdk 缺少参数" >&2; exit 2; }; SDK_ARG=$1 ;;
    --lint) DO_LINT=1 ;;
    --smoke) DO_SMOKE=1 ;;
    --release) RELEASE=1 ;;
    --clean) CLEAN=1 ;;
    --no-source-gate) SOURCE_GATE=0 ;;
    --allow-missing-tools) ALLOW_MISSING=1 ;;
    --strict) STRICT="--strict" ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1（--help 查看用法）" >&2; exit 2 ;;
  esac
  shift
done

if [ -n "$DEVICE" ]; then
  ANDROID_SERIAL=$DEVICE
  export ANDROID_SERIAL
fi

VARIANT="debug"
[ "$RELEASE" -eq 1 ] && VARIANT="release"

say() { echo; echo "=== $1 ==="; }

# ---------------------------------------------------------------- 环境解析
resolve_tools() {
  if [ -n "$BUILD_TOOLS_ARG" ]; then
    BUILD_TOOLS=$(python3 scripts/android_sdk.py build-tools --build-tools "$BUILD_TOOLS_ARG" 2>/dev/null) || BUILD_TOOLS=""
  elif [ -n "$SDK_ARG" ]; then
    BUILD_TOOLS=$(python3 scripts/android_sdk.py build-tools --sdk "$SDK_ARG" 2>/dev/null) || BUILD_TOOLS=""
  else
    BUILD_TOOLS=$(python3 scripts/android_sdk.py build-tools 2>/dev/null) || BUILD_TOOLS=""
  fi
}

describe_sdk() {
  SDK_REASON=$(python3 scripts/android_sdk.py check 2>/dev/null | python3 -c '
import json, sys
try:
    info = json.load(sys.stdin)
except Exception:
    print("SDK 状态未知")
else:
    if info.get("error"):
        print(info["error"])
    else:
        print("SDK: %s（来源 %s）" % (info.get("sdk_root"), info.get("sdk_source")))
' 2>/dev/null) || SDK_REASON=""
}

resolve_tools
describe_sdk

echo "工程根: $ROOT"
echo "模式:   $([ "$EXECUTE" -eq 1 ] && echo '执行 --execute' || echo '仅打印（加 --execute 才运行）')"
echo "变体:   $VARIANT"
if [ -n "$BUILD_TOOLS" ]; then
  echo "build-tools: $BUILD_TOOLS"
else
  echo "build-tools: 未解析到 36.0.0"
  [ -n "$SDK_REASON" ] && echo "  $SDK_REASON"
fi
[ -n "$DEVICE" ] && echo "目标设备: $DEVICE"

# 命令计划（打印与执行共用同一份定义，避免文档与行为漂移）
GRADLE="./gradlew --no-daemon"
UNIT_TASK=":app:testDebugUnitTest"
ASSEMBLE_TASK=":app:assembleDebug"
[ "$RELEASE" -eq 1 ] && ASSEMBLE_TASK=":app:assembleRelease"
UNIT_XML="app/build/test-results/testDebugUnitTest"
APK="app/build/outputs/apk/$VARIANT/app-$VARIANT.apk"
INST_XML="app/build/outputs/androidTest-results/connected"

if [ "$SOURCE_GATE" -eq 1 ]; then
  say "0. 源码静态门禁（离线，无需 SDK）"
  echo "\$ python3 scripts/verify_source.py"
fi

if [ "$CLEAN" -eq 1 ]; then
  say "0b. 清理构建产物"
  echo "\$ $GRADLE clean --stacktrace"
fi

say "1. JVM 单测"
echo "\$ $GRADLE $UNIT_TASK --stacktrace"

say "2. 单测结果门禁（无报告 = 失败）"
echo "\$ python3 scripts/verify_results.py $UNIT_XML"

say "3. 组装 $VARIANT APK"
echo "\$ $GRADLE $ASSEMBLE_TASK --stacktrace"

if [ "$DO_LINT" -eq 1 ]; then
  say "3b. Lint"
  echo "\$ $GRADLE :app:lintDebug --stacktrace"
fi

say "4. APK 产物门禁（zip/manifest/签名）"
if [ -n "$BUILD_TOOLS" ]; then
  echo "\$ python3 scripts/verify_apk.py --build-tools $BUILD_TOOLS $APK $STRICT"
else
  echo "\$ python3 scripts/verify_apk.py --build-tools <build-tools/36.0.0> $APK"
  echo "#   未解析到 build-tools 36.0.0：执行模式下该步会 FAIL（可用 --build-tools 指定）"
fi

if [ "$INSTRUMENTED" -eq 1 ]; then
  say "5. 仪器测试（需 --device）"
  if [ -n "$DEVICE" ]; then
    echo "\$ ANDROID_SERIAL=$DEVICE $GRADLE :app:connectedDebugAndroidTest --stacktrace"
  else
    echo "\$ $GRADLE :app:connectedDebugAndroidTest --stacktrace   # 未给 --device，不会执行"
  fi
  say "6. 仪器结果门禁"
  echo "\$ python3 scripts/verify_results.py --require TaskStoreInstrumentedTest --require HomeProfileStoreInstrumentedTest --require OccurrenceStoreInstrumentedTest --require NotificationPrivacyInstrumentedTest --require WifiSnapshotContractInstrumentedTest --require MainActivityStartupTest $INST_XML"
else
  say "5. 仪器测试（未启用）"
  echo "#   需要真机/模拟器时追加：--instrumented --device <adb serial>"
fi

if [ "$DO_SMOKE" -eq 1 ]; then
  say "7. 安装 + 冷启动冒烟（需 --device）"
  echo "\$ adb -s ${DEVICE:-<serial>} install -r $APK"
  echo "\$ adb -s ${DEVICE:-<serial>} shell am start -W -n com.openminis.leavehome/.MainActivity"
fi

say "证据采集（可选，输出到 build/ 下，不入库）"
echo '$ python3 scripts/capture_verification.py --build-log <build.log> --launch-report <launch.txt>'
echo '$ python3 scripts/capture_verification.py --output app/build/reports/verification/evidence.json'

if [ "$EXECUTE" -ne 1 ]; then
  echo
  echo "未执行任何命令。加 --execute 运行上述步骤；仪器测试需 --instrumented --device。"
  exit 0
fi

# ---------------------------------------------------------------- 执行
command -v python3 >/dev/null 2>&1 || { echo "[FAIL] 缺少 python3（门禁脚本依赖它）" >&2; exit 1; }
command -v java >/dev/null 2>&1 || { echo "[FAIL] 缺少 java（需要 JDK 17）" >&2; exit 1; }
JAVA_MAJOR=$(java -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n1)
if [ -n "$JAVA_MAJOR" ] && [ "$JAVA_MAJOR" -lt 17 ]; then
  echo "[FAIL] 检测到 Java $JAVA_MAJOR，本工程要求 JDK 17（Gradle 9.1.0 / AGP 9.0.1）" >&2
  exit 1
fi

if [ "$INSTRUMENTED" -eq 1 ] && [ -z "$DEVICE" ]; then
  echo "[FAIL] --instrumented 需要 --device <serial>：本脚本不会自行挑选设备" >&2
  exit 1
fi
if [ "$DO_SMOKE" -eq 1 ] && [ -z "$DEVICE" ]; then
  echo "[FAIL] --smoke 需要 --device <serial>：安装/启动目标必须显式指定" >&2
  exit 1
fi

if [ "$INSTRUMENTED" -eq 1 ] || [ "$DO_SMOKE" -eq 1 ]; then
  command -v adb >/dev/null 2>&1 || { echo "[FAIL] 缺少 adb（platform-tools）" >&2; exit 1; }
  if ! adb -s "$DEVICE" get-state >/dev/null 2>&1; then
    echo "[FAIL] adb 看不到设备 $DEVICE（adb devices 确认后重试）" >&2
    exit 1
  fi
fi

run_step() {
  desc=$1; shift
  echo
  echo ">>> $desc"
  "$@" || { echo "[FAIL] 步骤失败: $desc" >&2; exit 1; }
}

if [ "$SOURCE_GATE" -eq 1 ]; then
  run_step "源码静态门禁" python3 scripts/verify_source.py
fi

if [ "$CLEAN" -eq 1 ]; then
  run_step "gradle clean" ./gradlew --no-daemon clean --stacktrace
fi

run_step "JVM 单测" ./gradlew --no-daemon "$UNIT_TASK" --stacktrace
run_step "单测结果门禁" python3 scripts/verify_results.py "$UNIT_XML"
run_step "组装 $VARIANT" ./gradlew --no-daemon "$ASSEMBLE_TASK" --stacktrace

if [ "$DO_LINT" -eq 1 ]; then
  run_step "Lint" ./gradlew --no-daemon :app:lintDebug --stacktrace
fi

if [ -z "$BUILD_TOOLS" ]; then
  echo "[FAIL] 无法确定 build-tools 36.0.0；请用 --build-tools 指定或配置 SDK（详见 docs/BUILDING.md）" >&2
  exit 1
fi
set -- --build-tools "$BUILD_TOOLS" "$APK"
[ "$ALLOW_MISSING" -eq 1 ] && set -- "$@" --allow-missing-tools
[ -n "$STRICT" ] && set -- "$@" --strict
run_step "APK 产物门禁" python3 scripts/verify_apk.py "$@"

if [ "$INSTRUMENTED" -eq 1 ]; then
  run_step "仪器测试" ./gradlew --no-daemon :app:connectedDebugAndroidTest --stacktrace
  run_step "仪器结果门禁" python3 scripts/verify_results.py \
    --require TaskStoreInstrumentedTest \
    --require HomeProfileStoreInstrumentedTest \
    --require OccurrenceStoreInstrumentedTest \
    --require NotificationPrivacyInstrumentedTest \
    --require WifiSnapshotContractInstrumentedTest \
    --require MainActivityStartupTest \
    "$INST_XML"
fi

if [ "$DO_SMOKE" -eq 1 ]; then
  run_step "安装 APK" adb -s "$DEVICE" install -r "$APK"
  run_step "冷启动冒烟" adb -s "$DEVICE" shell am start -W -n com.openminis.leavehome/.MainActivity
fi

echo
echo "全部门禁通过（仅代表本次机器上实际执行的步骤）。"
