#!/usr/bin/env python3
"""离家提醒 · 源码静态门禁 (verify_source.py)

确定性静态检查：不联网、不编译、不运行 Gradle、不触碰设备。
覆盖：包名/构建契约、备份配置、组件 exported、权限面、敏感打印、
外联 URL/网络 API、UTF-8/NUL、核心文件清单、旧 com.example 残留、
androidTest 的 SharedPreferences 隔离与 JUnit4 注解。

用法:
    python3 scripts/verify_source.py                # 默认以脚本上级目录为 root
    python3 scripts/verify_source.py --root .       # 显式指定工程根
    python3 scripts/verify_source.py --quiet        # 只输出 FAIL/WARN 与汇总

退出码: 0 = 通过（WARN 不阻断）; 1 = 存在 FAIL
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
APP_ID = "com.openminis.leavehome"

# 核心必须文件（相对工程根）。缺失或为空 => FAIL。
REQUIRED_FILES = [
    "settings.gradle.kts",
    "build.gradle.kts",
    "gradle.properties",
    "gradle/libs.versions.toml",
    "app/build.gradle.kts",
    "app/src/main/AndroidManifest.xml",
    "app/src/main/kotlin/com/openminis/leavehome/MainActivity.kt",
    "app/src/main/kotlin/com/openminis/leavehome/Navigation.kt",
    "app/src/main/kotlin/com/openminis/leavehome/data/TaskModels.kt",
    "app/src/main/kotlin/com/openminis/leavehome/data/TaskStore.kt",
    "app/src/main/kotlin/com/openminis/leavehome/data/HomeProfile.kt",
    "app/src/main/kotlin/com/openminis/leavehome/data/MonitorStateMachine.kt",
    "app/src/main/res/values/strings.xml",
    "app/src/main/res/xml/backup_rules.xml",
    "app/src/main/res/xml/data_extraction_rules.xml",
    "app/src/test/kotlin/com/openminis/leavehome/data/TaskRulesTest.kt",
    "app/src/androidTest/kotlin/com/openminis/leavehome/IsolatedPrefsContext.kt",
    "app/src/androidTest/kotlin/com/openminis/leavehome/data/TaskStoreInstrumentedTest.kt",
    "app/src/androidTest/kotlin/com/openminis/leavehome/data/HomeProfileStoreInstrumentedTest.kt",
    "app/src/androidTest/kotlin/com/openminis/leavehome/MainActivityStartupTest.kt",
    "docs/ACCEPTANCE.md",
    "docs/BUILDING.md",
    "scripts/verify_source.py",
    "scripts/verify_results.py",
    "scripts/verify_apk.py",
    "scripts/android_sdk.py",
    "scripts/capture_verification.py",
    "scripts/build_and_test.sh",
    "local.properties.template",
]

# 允许的权限面：离线单机 App，不应有 INTERNET。
EXPECTED_PERMISSIONS = {
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_BACKGROUND_LOCATION",
    "android.permission.ACCESS_WIFI_STATE",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.VIBRATE",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_LOCATION",
    "android.permission.RECEIVE_BOOT_COMPLETED",
}
FORBIDDEN_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.READ_PHONE_STATE",
    "android.permission.READ_SMS",
    "android.permission.ACCESS_MEDIA_LOCATION",
}

SYSTEM_BROADCAST_ACTIONS = {
    "android.intent.action.BOOT_COMPLETED",
    "android.intent.action.LOCKED_BOOT_COMPLETED",
    "android.intent.action.MY_PACKAGE_REPLACED",
    "android.intent.action.QUICKBOOT_POWERON",
}

TEXT_SUFFIXES = {".kt", ".java", ".xml", ".kts", ".toml", ".properties", ".py", ".sh", ".md"}
SKIP_DIR_NAMES = {"build", ".gradle", ".kotlin", ".git", ".idea", "captures", "outputs"}


class Report:
    def __init__(self) -> None:
        self.rows: list[tuple[str, str, str]] = []

    def ok(self, name: str, detail: str = "") -> None:
        self.rows.append(("PASS", name, detail))

    def warn(self, name: str, detail: str = "") -> None:
        self.rows.append(("WARN", name, detail))

    def fail(self, name: str, detail: str = "") -> None:
        self.rows.append(("FAIL", name, detail))

    @property
    def failures(self) -> int:
        return sum(1 for r in self.rows if r[0] == "FAIL")

    def render(self, quiet: bool) -> None:
        for level, name, detail in self.rows:
            if quiet and level == "PASS":
                continue
            line = f"[{level}] {name}"
            if detail:
                line += f" — {detail}"
            print(line)
        passed = sum(1 for r in self.rows if r[0] == "PASS")
        warned = sum(1 for r in self.rows if r[0] == "WARN")
        print()
        print(f"汇总: {passed} PASS / {warned} WARN / {self.failures} FAIL")
        print("GATE: " + ("FAIL" if self.failures else "PASS"))


def paren_arg(src: str, open_idx: int) -> str:
    """从 '(' 的下标开始，返回配对括号内的原文。"""
    depth, i = 0, open_idx
    while i < len(src):
        if src[i] == "(":
            depth += 1
        elif src[i] == ")":
            depth -= 1
            if depth == 0:
                return src[open_idx + 1: i]
        i += 1
    return src[open_idx + 1:]


def read_text_safe(path: Path) -> str | None:
    """读取 UTF-8 文本；不可解码或含 NUL 时返回 None（编码门禁已单独报 FAIL）。"""
    try:
        raw = path.read_bytes()
    except OSError:
        return None
    if b"\x00" in raw:
        return None
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        return None


def iter_text_files(root: Path) -> list[Path]:
    out: list[Path] = []
    for base in (root / "app" / "src", root / "scripts", root / "docs"):
        if not base.exists():
            continue
        for p in base.rglob("*"):
            if not p.is_file() or p.suffix not in TEXT_SUFFIXES:
                continue
            if any(part in SKIP_DIR_NAMES for part in p.relative_to(root).parts):
                continue
            out.append(p)
    for p in root.iterdir():
        if p.is_file() and p.suffix in {".kts", ".properties", ".toml", ".md"}:
            out.append(p)
    return sorted(set(out))


def lex_kotlin(src: str) -> tuple[str, str]:
    """返回 (去注释保留字面量, 去注释去字面量)，两者与原文**等长**。

    逐字符扫描，正确处理 // 注释、/* */ 注释、普通字符串、原始字符串与字符字面量，
    避免“URL 里的 //”被误判为注释；等长保证可以从任一版本取下标回溯另一版本。
    """
    n = len(src)
    keep = list(src)
    code = list(src)
    i = 0
    while i < n:
        if src.startswith("//", i):
            j = src.find("\n", i)
            end = n if j < 0 else j
            for k in range(i, end):
                keep[k] = code[k] = " "
            i = end
            continue
        if src.startswith("/*", i):
            j = src.find("*/", i + 2)
            end = n if j < 0 else j + 2
            for k in range(i, end):
                if src[k] != "\n":
                    keep[k] = code[k] = " "
            i = end
            continue
        if src.startswith('"""', i):
            j = src.find('"""', i + 3)
            end = n if j < 0 else j + 3
            for k in range(i, end):
                if src[k] != "\n":
                    code[k] = " "
            i = end
            continue
        if src[i] == '"' or src[i] == "'":
            quote = src[i]
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == quote:
                    j += 1
                    break
                if src[j] == "\n":
                    break
                j += 1
            end = min(j, n)
            for k in range(i, end):
                if src[k] != "\n":
                    code[k] = " "
            if quote == '"':
                # 恢复 ${...} 模板表达式：模板里的变量同样可能泄漏家庭网络/坐标
                for tm in re.finditer(r"\$\{[^{}]*\}", src[i:end]):
                    for k in range(i + tm.start(), i + tm.end()):
                        code[k] = src[k]
            i = end
            continue
        i += 1
    return "".join(keep), "".join(code)


def strip_kt_comments(src: str) -> str:
    return lex_kotlin(src)[0]


def check_encoding(root: Path, rep: Report) -> None:
    bad_utf8: list[str] = []
    nul_files: list[str] = []
    bom_files: list[str] = []
    for p in iter_text_files(root):
        raw = p.read_bytes()
        if b"\x00" in raw:
            nul_files.append(str(p.relative_to(root)))
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            bad_utf8.append(f"{p.relative_to(root)} ({exc.reason} @ {exc.start})")
            continue
        if text.startswith("\ufeff"):
            bom_files.append(str(p.relative_to(root)))
    if bad_utf8:
        rep.fail("文本编码 UTF-8", "; ".join(bad_utf8[:6]) + (" ..." if len(bad_utf8) > 6 else ""))
    else:
        rep.ok("文本编码 UTF-8", "全部源码/配置可严格解码")
    if nul_files:
        rep.fail("无 NUL 字节", ", ".join(nul_files[:6]))
    else:
        rep.ok("无 NUL 字节", "未发现二进制污染")
    if bom_files:
        rep.warn("无 UTF-8 BOM", ", ".join(bom_files[:6]))


def check_required_files(root: Path, rep: Report) -> None:
    missing = [rel for rel in REQUIRED_FILES if not (root / rel).is_file()]
    empty = [rel for rel in REQUIRED_FILES if (root / rel).is_file() and (root / rel).stat().st_size == 0]
    if missing:
        rep.fail("核心文件清单", "缺失: " + ", ".join(missing))
    elif empty:
        rep.fail("核心文件清单", "空文件: " + ", ".join(empty))
    else:
        rep.ok("核心文件清单", f"{len(REQUIRED_FILES)} 个核心文件齐全且非空")


def check_legacy_package(root: Path, rep: Report) -> None:
    legacy_dirs = [p for p in (root / "app" / "src").rglob("example") if p.is_dir()]
    hits: list[str] = []
    self_path = Path(__file__).resolve()
    # 只认“真正的代码引用”（package/import/namespace/applicationId），
    # 本门禁脚本自身对旧包名的字符串描述不算残留。
    legacy_ref = re.compile(
        r"(?:^|\n)\s*(?:package|import)\s+com\.example(?:\.|$)"
        r"|namespace\s*=\s*\"com\.example"
        r"|applicationId\s*=\s*\"com\.example"
    )
    for p in iter_text_files(root):
        if p.resolve() == self_path or "scripts" in p.relative_to(root).parts:
            continue
        try:
            text = p.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        if legacy_ref.search(text):
            hits.append(str(p.relative_to(root)))
    compiled = [
        str(p.relative_to(root))
        for p in (root / "app" / "src").rglob("*")
        if p.is_file() and p.suffix in {".class", ".jar", ".dex", ".apk"}
    ]
    if legacy_dirs or hits:
        rep.fail("旧包名残留", f"目录: {[str(d.relative_to(root)) for d in legacy_dirs]} 引用: {hits[:5]}")
    else:
        rep.ok("旧包名残留", "无 com.example.* 目录，无 package/import/namespace 引用")
    if compiled:
        rep.fail("无编译产物混入源码", ", ".join(compiled[:6]))
    else:
        rep.ok("无编译产物混入源码", "app/src 下无 .class/.jar/.dex/.apk")


def parse_manifest(root: Path) -> tuple[ET.Element, Path]:
    path = root / "app" / "src" / "main" / "AndroidManifest.xml"
    return ET.parse(path).getroot(), path


def check_build_contract(root: Path, rep: Report, manifest: ET.Element) -> None:
    app_gradle = read_text_safe(root / "app" / "build.gradle.kts") or ""
    libs = read_text_safe(root / "gradle" / "libs.versions.toml") or ""

    def grab(pattern: str, text: str) -> str | None:
        m = re.search(pattern, text)
        return m.group(1) if m else None

    namespace = grab(r'namespace\s*=\s*"([^"]+)"', app_gradle)
    app_id = grab(r'applicationId\s*=\s*"([^"]+)"', app_gradle)
    compile_sdk = grab(r"compileSdk\s*=\s*(\d+)", app_gradle)
    min_sdk = grab(r"minSdk\s*=\s*(\d+)", app_gradle)
    target_sdk = grab(r"targetSdk\s*=\s*(\d+)", app_gradle)
    agp = grab(r'androidGradlePlugin\s*=\s*"([^"]+)"', libs)
    jvm = grab(r"jvmToolchain\(\s*(\d+)\s*\)", app_gradle) or grab(
        r"JavaVersion\.VERSION_(\d+)", app_gradle
    )

    problems: list[str] = []
    if namespace != APP_ID:
        problems.append(f"namespace={namespace!r} 期望 {APP_ID!r}")
    if app_id != APP_ID:
        problems.append(f"applicationId={app_id!r} 期望 {APP_ID!r}")
    manifest_pkg = manifest.get("package")
    if manifest_pkg and manifest_pkg != APP_ID:
        problems.append(f"manifest package={manifest_pkg!r} 与 namespace 冲突")
    if compile_sdk != "36":
        problems.append(f"compileSdk={compile_sdk!r} 期望 36")
    if target_sdk != "36":
        problems.append(f"targetSdk={target_sdk!r} 期望 36")
    if min_sdk != "24":
        problems.append(f"minSdk={min_sdk!r} 期望 24")
    if agp != "9.0.1":
        problems.append(f"AGP={agp!r} 期望 9.0.1")
    if jvm != "17":
        problems.append(f"JVM target={jvm!r} 期望 17")
    if "isCoreLibraryDesugaringEnabled = true" not in app_gradle:
        problems.append("未启用 core library desugaring（java.time 在 minSdk 24 需要）")

    if problems:
        rep.fail("构建契约", "; ".join(problems))
    else:
        rep.ok("构建契约", "namespace/applicationId=com.openminis.leavehome, compile/target=36, min=24, AGP 9.0.1, JVM 17, desugar 开启")

    runner = grab(r'testInstrumentationRunner\s*=\s*"([^"]+)"', app_gradle)
    if runner is None:
        rep.warn(
            "仪器测试 runner",
            "app/build.gradle.kts 未设置 testInstrumentationRunner；JUnit4/AndroidJUnit4 测试需要 androidx.test.runner.AndroidJUnitRunner（由构建负责人添加，本门禁不改构建文件）",
        )
    elif runner != "androidx.test.runner.AndroidJUnitRunner":
        rep.fail("仪器测试 runner", f"testInstrumentationRunner={runner!r}，需 androidx.test.runner.AndroidJUnitRunner")
    else:
        rep.ok("仪器测试 runner", runner)


def check_permissions(rep: Report, manifest: ET.Element) -> None:
    declared = {
        el.get(ANDROID_NS + "name", "")
        for el in manifest.findall("uses-permission")
    } | {
        el.get(ANDROID_NS + "name", "")
        for el in manifest.findall("uses-permission-sdk-23")
    }
    forbidden = declared & FORBIDDEN_PERMISSIONS
    unknown = declared - EXPECTED_PERMISSIONS - FORBIDDEN_PERMISSIONS
    missing = EXPECTED_PERMISSIONS - declared
    if forbidden:
        rep.fail("权限面", "出现禁用权限: " + ", ".join(sorted(forbidden)))
    elif unknown:
        rep.fail("权限面", "出现未登记权限: " + ", ".join(sorted(unknown)))
    elif missing:
        rep.warn("权限面", "缺少预期权限: " + ", ".join(sorted(missing)))
    else:
        rep.ok("权限面", f"{len(declared)} 项权限均在白名单内，无 INTERNET")


def check_backup(rep: Report, root: Path, manifest: ET.Element) -> None:
    app = manifest.find("application")
    if app is None:
        rep.fail("备份配置", "manifest 缺少 <application>")
        return
    allow = app.get(ANDROID_NS + "allowBackup")
    full = app.get(ANDROID_NS + "fullBackupContent")
    rules = app.get(ANDROID_NS + "dataExtractionRules")
    problems: list[str] = []
    if allow != "false":
        problems.append(f"allowBackup={allow!r}，家庭 Wi-Fi/坐标不得进入云备份，必须为 false")
    for attr, value in (("fullBackupContent", full), ("dataExtractionRules", rules)):
        if not value:
            problems.append(f"缺少 {attr}")
            continue
        rel = value.removeprefix("@xml/")
        path = root / "app" / "src" / "main" / "res" / "xml" / f"{rel}.xml"
        if not path.is_file():
            problems.append(f"{attr} 指向的 {rel}.xml 不存在")
            continue
        body = re.sub(r"<!--.*?-->", "", read_text_safe(path) or "", flags=re.S)
        if re.search(r"<(include|cloud-backup[^>]*>\s*<include)\b", body):
            problems.append(f"{rel}.xml 含 <include>（可能把 sharedpref 纳入备份）")
        if "sharedpref" in body and "<include" in body:
            problems.append(f"{rel}.xml 显式包含 sharedpref 域")
    if problems:
        rep.fail("备份配置", "; ".join(problems))
    else:
        rep.ok("备份配置", "allowBackup=false + backup_rules/data_extraction_rules 存在且无 include")


def check_components(rep: Report, manifest: ET.Element) -> None:
    app = manifest.find("application")
    if app is None:
        rep.fail("组件 exported", "manifest 缺少 <application>")
        return
    problems: list[str] = []
    exported_receivers: list[str] = []
    for tag in ("activity", "activity-alias", "service", "receiver", "provider"):
        for el in app.findall(tag):
            name = el.get(ANDROID_NS + "name", "?")
            exported = el.get(ANDROID_NS + "exported")
            perm = el.get(ANDROID_NS + "permission")
            filters = el.findall("intent-filter")
            actions = {
                a.get(ANDROID_NS + "name", "")
                for f in filters
                for a in f.findall("action")
            }
            if exported is None:
                problems.append(f"{tag} {name} 未显式声明 android:exported")
                continue
            if exported != "true":
                continue
            if not filters:
                problems.append(f"{tag} {name} exported=true 但没有 intent-filter（无意义暴露）")
            if tag in ("service", "provider") and not perm:
                problems.append(f"{tag} {name} exported=true 且无 android:permission")
            if tag == "receiver":
                exported_receivers.append(name)
                custom = sorted(a for a in actions if a.startswith("com.openminis."))
                if custom:
                    problems.append(f"receiver {name} 以 exported=true 暴露应用私有 action: {custom}")
                if not perm:
                    stray = sorted(actions - SYSTEM_BROADCAST_ACTIONS)
                    if stray:
                        problems.append(f"receiver {name} exported=true 暴露非系统广播: {stray}")
                    if not actions:
                        problems.append(f"receiver {name} exported=true 未声明任何 action")
            if tag in ("activity", "activity-alias") and "android.intent.action.MAIN" not in actions:
                problems.append(f"{tag} {name} exported=true 但不是 LAUNCHER 入口")
    if problems:
        rep.fail("组件 exported", "; ".join(problems))
    else:
        rep.ok("组件 exported", "所有组件显式声明 exported；导出 receiver 仅限系统广播")
    if exported_receivers:
        rep.ok("导出 receiver 清单", ", ".join(sorted(set(exported_receivers))))
    # 前台服务类型必须是 location（与 FOREGROUND_SERVICE_LOCATION 权限对应）
    fgs = [
        el
        for el in app.findall("service")
        if (el.get(ANDROID_NS + "foregroundServiceType") or "") != ""
    ]
    bad_fgs = [
        el.get(ANDROID_NS + "name")
        for el in fgs
        if "location" not in (el.get(ANDROID_NS + "foregroundServiceType") or "")
    ]
    if bad_fgs:
        rep.fail("前台服务类型", "非 location 类型: " + ", ".join(bad_fgs))
    elif fgs:
        rep.ok("前台服务类型", "location 前台服务声明正确")


def main_sources(root: Path) -> list[Path]:
    base = root / "app" / "src" / "main" / "kotlin"
    return sorted(p for p in base.rglob("*.kt") if p.is_file())


def check_no_network(root: Path, rep: Report, manifest: ET.Element) -> None:
    declared = {el.get(ANDROID_NS + "name", "") for el in manifest.findall("uses-permission")}
    url_hits: list[str] = []
    net_imports: list[str] = []
    view_hits: list[str] = []
    for p in main_sources(root):
        raw = read_text_safe(p)
        if raw is None:
            continue
        keep, code = lex_kotlin(raw)  # keep: 去注释保留字面量；code: 去注释去字面量
        rel = str(p.relative_to(root))
        for m in re.finditer(r"https?://[^\s\"']+", keep):
            url_hits.append(f"{rel}:{keep[: m.start()].count(chr(10)) + 1} {m.group(0)[:60]}")
        if re.search(r"^\s*import\s+(java\.net\.|okhttp3\.|javax\.net\.)", code, flags=re.M):
            net_imports.append(rel)
        if "Intent.ACTION_VIEW" in code and re.search(r"https?://", keep):
            view_hits.append(rel)
    if "android.permission.INTERNET" in declared:
        rep.fail("离线约束", "manifest 声明了 INTERNET")
    elif url_hits:
        rep.fail("离线约束", "主源码含硬编码 URL: " + "; ".join(url_hits[:5]))
    elif net_imports:
        rep.fail("离线约束", "主源码引入网络 API: " + ", ".join(sorted(set(net_imports))))
    elif view_hits:
        rep.warn("离线约束", "疑似用 ACTION_VIEW 打开外部链接: " + ", ".join(sorted(set(view_hits))))
    else:
        rep.ok("离线约束", "无 INTERNET、无 URL 字面量、无 java.net/okhttp 引用")


# 注意：不排除前缀点号 —— `profile.bssid` 正是最典型的泄漏写法
SENSITIVE_IDENT = re.compile(r"(?<![\w])(bssid|ssid|latitude|longitude|accuracy)(?![\w])", re.I)


def check_sensitive_logs(root: Path, rep: Report) -> None:
    prints: list[str] = []
    leaks: list[str] = []
    for p in main_sources(root):
        raw = read_text_safe(p)
        if raw is None:
            continue
        keep, code = lex_kotlin(raw)
        rel = str(p.relative_to(root))
        for m in re.finditer(r"\b(println|printStackTrace|System\.out\.print\w*)\s*\(", code):
            line = code[: m.start()].count("\n") + 1
            prints.append(f"{rel}:{line} {m.group(1)}")
        for m in re.finditer(r"\bLog\s*\.\s*[vdwie]\s*\(", code):
            start = m.end()
            depth, idx = 1, start
            while idx < len(code) and depth:
                if code[idx] == "(":
                    depth += 1
                elif code[idx] == ")":
                    depth -= 1
                idx += 1
            args = keep[start: idx - 1]
            # 剥离字面量后再找敏感标识符：日志文案里写 "bssid" 不算泄漏，拼接变量才算
            hit = SENSITIVE_IDENT.search(lex_kotlin(args)[1])
            if hit:
                line = code[: m.start()].count("\n") + 1
                leaks.append(f"{rel}:{line} 打印 {hit.group(1)}")
    if prints:
        rep.fail("敏感打印", "使用 println/printStackTrace/System.out: " + "; ".join(prints[:6]))
    elif leaks:
        rep.fail("敏感打印", "Log 输出家庭网络/坐标字段: " + "; ".join(leaks[:6]))
    else:
        rep.ok("敏感打印", "无 stdout 打印，Log 未输出 bssid/ssid/latitude/longitude/accuracy")


def resolve_prefs_name(args: str, code: str) -> str | None:
    """把 getSharedPreferences 的第一个实参解析成文件名。

    支持字面量与同文件内的 `const val XXX = "..."`（含 `private const val`）。
    """
    lit = re.search(r'"([^"]+)"', args)
    if lit:
        return lit.group(1)
    ident = re.match(r"\s*([A-Za-z_][\w.]*)", args)
    if not ident:
        return None
    key = ident.group(1).rsplit(".", 1)[-1]
    const = re.search(
        r"(?:const\s+val|val)\s+" + re.escape(key) + r'\s*(?::\s*String\s*)?=\s*"([^"]+)"',
        code,
    )
    return const.group(1) if const else None


def check_private_prefs(root: Path, rep: Report) -> None:
    world = []
    problems: list[str] = []
    sensitive_store = re.compile(r"(bssid|latitude|longitude|accuracy)", re.I)
    for p in main_sources(root):
        text = read_text_safe(p)
        if text is None:
            continue
        code = strip_kt_comments(text)
        rel = str(p.relative_to(root))
        if re.search(r"MODE_WORLD_(READABLE|WRITABLE)", code):
            world.append(rel)
        for m in re.finditer(r"getSharedPreferences\s*\(", code):
            args = paren_arg(code, m.end() - 1)
            line = code[: m.start()].count("\n") + 1
            if "MODE_PRIVATE" not in args:
                problems.append(f"{rel}:{line} getSharedPreferences 未使用 MODE_PRIVATE")
            name = resolve_prefs_name(args, code)
            if name is None:
                problems.append(f"{rel}:{line} getSharedPreferences 文件名无法静态解析，无法审计")
            elif sensitive_store.search(code) and name != "leave_home_local":
                problems.append(
                    f"{rel}:{line} 含家庭网络/坐标字段，却写入 {name}（应为 leave_home_local）"
                )
    if world:
        problems.append("出现 MODE_WORLD_*: " + ", ".join(world))
    if problems:
        rep.fail("私有存储", "; ".join(problems))
    else:
        rep.ok("私有存储", "所有 getSharedPreferences 均为 MODE_PRIVATE；含 BSSID/坐标的 Store 均落在 leave_home_local")


def check_android_test(root: Path, rep: Report) -> None:
    base = root / "app" / "src" / "androidTest" / "kotlin" / "com" / "openminis" / "leavehome"
    files = sorted(base.rglob("*.kt")) if base.exists() else []
    if not files:
        rep.fail("仪器测试", "androidTest 下没有测试源码")
        return
    problems: list[str] = []
    test_count = 0
    for p in files:
        raw = read_text_safe(p)
        if raw is None:
            continue
        rel = str(p.relative_to(root))
        code_view = strip_kt_comments(raw)
        annotations = len(re.findall(r"^\s*@Test\b", raw, flags=re.M))
        if annotations:
            test_count += annotations
            if not re.search(r"@RunWith\(\s*AndroidJUnit4::class\s*\)", raw):
                problems.append(f"{rel} 缺少 @RunWith(AndroidJUnit4::class)")
        for ctor in re.finditer(r"\b(TaskStore|HomeProfileStore)\s*\(", code_view):
            arg = paren_arg(code_view, ctor.end() - 1)
            if "isolated" not in arg.lower() and "testcontext" not in arg.lower():
                line = code_view[: ctor.start()].count("\n") + 1
                problems.append(
                    f"{rel}:{line} 用非隔离 Context 构造 {ctor.group(1)}（实参 `{arg.strip()[:40]}`）"
                )
        if re.search(r"getSharedPreferences\(", raw) and "IsolatedPrefsContext" not in raw and annotations:
            problems.append(f"{rel} 直接操作 SharedPreferences 且未使用隔离封装")
        if re.search(r"LocationServices|getFusedLocationProviderClient|LocationManager", raw):
            problems.append(f"{rel} 触碰真实定位 API")
        if re.search(r"NotificationManagerCompat\.from\([^)]*\)\.notify\(", raw):
            problems.append(f"{rel} 会发真实通知")
        if re.search(r"startForegroundService|startService\(", raw):
            problems.append(f"{rel} 会启动服务")
    helper = base / "IsolatedPrefsContext.kt"
    if helper.is_file():
        code = read_text_safe(helper) or ""
        if "deleteSharedPreferences" not in code:
            problems.append("IsolatedPrefsContext 未清理测试 prefs")
        if "test_iso_" not in code:
            problems.append("IsolatedPrefsContext 未使用 test 前缀文件名")
    else:
        problems.append("缺少 IsolatedPrefsContext.kt")
    if test_count < 6:
        problems.append(f"仪器测试用例过少（@Test 共 {test_count} 个）")
    if problems:
        rep.fail("仪器测试隔离", "; ".join(problems))
    else:
        rep.ok(
            "仪器测试隔离",
            f"{len(files)} 个文件 / {test_count} 个 @Test；数据类测试全部经隔离 Context，"
            "无直接 prefs 操作，未触碰定位 API / 真实通知 / 服务启动",
        )


def check_docs(root: Path, rep: Report) -> None:
    p = root / "docs" / "ACCEPTANCE.md"
    if not p.is_file():
        rep.fail("验收文档", "docs/ACCEPTANCE.md 缺失")
        return
    text = read_text_safe(p) or ""
    need = ["门禁", "未测", "GMS"]
    missing = [k for k in need if k not in text]
    if missing:
        rep.fail("验收文档", "缺少章节/说明: " + ", ".join(missing))
    elif len(text) < 2000:
        rep.warn("验收文档", f"篇幅偏短（{len(text)} 字符）")
    else:
        rep.ok("验收文档", "docs/ACCEPTANCE.md 覆盖门禁/未测/GMS 说明")


def main() -> int:
    ap = argparse.ArgumentParser(description="离家提醒源码静态门禁")
    ap.add_argument("--root", default=str(Path(__file__).resolve().parent.parent), help="工程根目录")
    ap.add_argument("--quiet", action="store_true", help="只打印 WARN/FAIL")
    args = ap.parse_args()

    root = Path(args.root).resolve()
    rep = Report()
    if not (root / "app").is_dir():
        print(f"[FAIL] 工程根无效: {root}（未找到 app/）")
        print("GATE: FAIL")
        return 1

    manifest, _ = parse_manifest(root)
    check_encoding(root, rep)
    check_required_files(root, rep)
    check_legacy_package(root, rep)
    check_build_contract(root, rep, manifest)
    check_permissions(rep, manifest)
    check_backup(rep, root, manifest)
    check_components(rep, manifest)
    check_no_network(root, rep, manifest)
    check_sensitive_logs(root, rep)
    check_private_prefs(root, rep)
    check_android_test(root, rep)
    check_docs(root, rep)

    rep.render(args.quiet)
    return 1 if rep.failures else 0


if __name__ == "__main__":
    sys.exit(main())
