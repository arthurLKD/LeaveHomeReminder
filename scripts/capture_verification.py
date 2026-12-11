#!/usr/bin/env python3
"""离家提醒 · 验收证据采集 (capture_verification.py)

把“机器上实际存在”的证据收敛成一份 JSON。原则：
  * 只记录能读到的东西；某项缺失就写 null + 状态，**绝不编造成功**。
  * 不绑定任何具体机器、用户名、SDK 路径或固定日志文件名。
  * 输出路径默认在 build/ 下（已被 .gitignore 排除），也可用 --output 指定。
  * 采集到的文本先做脱敏（MAC/BSSID、坐标、家目录/绝对机器路径）再落盘。

输入全部可选，缺省时自动发现：
  --build-log       Gradle 构建日志；缺省依次尝试 verification/*build*.log、
                    build.log、verification/release-check.log
  --launch-report   `adb shell am start -W ...` 的输出；缺省尝试
                    verification/*launch*.txt、verification/final-launch.txt
  --jvm-results     JUnit XML 目录；缺省 app/build/test-results/testDebugUnitTest
  --instrumented-results  仪器测试 XML 目录；缺省
                    app/build/outputs/androidTest-results/connected（不存在则记 missing）
  --lint-report     lint 文本报告；缺省 app/build/intermediates/.../lint-results-debug.txt
  --apk             APK 路径；缺省 app/build/outputs/apk/debug/app-debug.apk
  --environment-label  记录构建环境标签（如 "Ubuntu 24.04 / SDK 36"），默认不采集主机信息

判定规则：
  build log 含 "BUILD SUCCESSFUL" → success；含 "BUILD FAILED" → failed；
  两者都没有（或未提供）→ unknown。launch report 含 "Status: ok" → ok，
  含 "Error"/"Exception" → failed，其它 → unknown。unknown 不等于通过。

用法:
    python3 scripts/capture_verification.py
    python3 scripts/capture_verification.py --build-log out/build.log --launch-report out/launch.txt
    python3 scripts/capture_verification.py --output verification/generated/evidence.json

退出码: 0 = 已生成（不管证据是否齐全）；1 = 输入无法解析/输出写入失败
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_OUTPUT = ROOT / "app" / "build" / "reports" / "verification" / "evidence.json"

BUILD_LOG_CANDIDATES = (
    "verification/release-check.log",
    "verification/build.log",
    "verification/gradle-build.log",
    "build.log",
)
LAUNCH_CANDIDATES = (
    "verification/final-launch.txt",
    "verification/launch.txt",
    "verification/launch-report.txt",
)
MAX_TEXT = 4000

MAC_RE = re.compile(r"\b(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\b")
HOME_RE = re.compile(r"(?<![\w.])/(?:home|Users)/[^\s\"':]+")
ABS_PATH_RE = re.compile(r"(?<![\w.])/(?:data|opt|usr/local|mnt|srv)/[^\s\"':]*")
COORD_RE = re.compile(r"(?<![\w.])-?\d{1,3}\.\d{5,}(?![\w.])")
SECRET_RE = re.compile(
    r"(?i)\b(password|passwd|token|api[_-]?key|secret|keystore)\b\s*[:=]\s*\S+"
)


def scrub(text: str) -> str:
    """去掉可能属于个人/机器的内容；不是安全边界，只是避免把真实数据带进仓库。"""
    cleaned = MAC_RE.sub("<redacted-mac>", text)
    cleaned = SECRET_RE.sub(r"\1=<redacted>", cleaned)
    cleaned = HOME_RE.sub("<home>", cleaned)
    cleaned = ABS_PATH_RE.sub("<path>", cleaned)
    cleaned = COORD_RE.sub("<coord>", cleaned)
    if len(cleaned) > MAX_TEXT:
        cleaned = cleaned[:MAX_TEXT] + f"\n…（截断，原始 {len(text)} 字符）"
    return cleaned


def find_first(root: Path, candidates: tuple[str, ...]) -> Path | None:
    for rel in candidates:
        path = root / rel
        if path.is_file():
            return path
    return None


def discover(root: Path, pattern: str) -> Path | None:
    folder = root / "verification"
    if not folder.is_dir():
        return None
    for path in sorted(folder.glob(pattern)):
        if path.is_file():
            return path
    return None


def read_text(path: Path | None) -> str | None:
    if path is None or not path.is_file():
        return None
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None


def classify_build(text: str | None) -> dict[str, object]:
    if text is None:
        return {"status": "missing", "detail": "未提供/未找到构建日志"}
    if "BUILD SUCCESSFUL" in text:
        return {"status": "success", "detail": "日志含 BUILD SUCCESSFUL"}
    if "BUILD FAILED" in text:
        return {"status": "failed", "detail": "日志含 BUILD FAILED"}
    return {"status": "unknown", "detail": "日志既无 BUILD SUCCESSFUL 也无 BUILD FAILED"}


def classify_launch(text: str | None) -> dict[str, object]:
    if text is None:
        return {"status": "missing", "detail": "未提供/未找到启动报告"}
    if re.search(r"^\s*Status:\s*ok\s*$", text, re.M):
        detail = ["Status: ok"]
        activity = re.search(r"^\s*Activity:\s*(\S+)", text, re.M)
        if activity:
            detail.append(f"activity={activity.group(1)}")
        state = re.search(r"^\s*LaunchState:\s*(\S+)", text, re.M)
        if state:
            detail.append(f"state={state.group(1)}")
        if re.search(r"^\s*Error:", text, re.M) or "Exception" in text:
            return {"status": "failed", "detail": "同时出现 Error/Exception"}
        return {"status": "ok", "detail": " ".join(detail)}
    if re.search(r"Error|Exception|does not exist", text):
        return {"status": "failed", "detail": "启动输出含错误信息"}
    return {"status": "unknown", "detail": "启动输出无法判定（需要 am start -W 的 Status 行）"}


def parse_suites(folder: Path | None) -> dict[str, object]:
    if folder is None or not folder.is_dir():
        return {"status": "missing", "detail": "报告目录不存在"}
    files = sorted(folder.rglob("TEST-*.xml"))
    if not files:
        return {"status": "missing", "detail": f"{folder} 下无 TEST-*.xml"}
    classes: dict[str, int] = {}
    total = failed = 0
    problems: list[str] = []
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as exc:
            problems.append(f"{path.name}: XML 解析失败 ({exc})")
            continue
        for case in root.iter("testcase"):
            total += 1
            cls = case.get("classname") or "?"
            classes[cls] = classes.get(cls, 0) + 1
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                failed += 1
    if total == 0:
        return {"status": "unknown", "detail": "XML 存在但没有任何 testcase", "problems": problems}
    return {
        "status": "green" if failed == 0 and not problems else "not-green",
        "detail": f"{total} 个用例，非绿 {failed} 个",
        "classes": dict(sorted(classes.items())),
        "problems": problems,
    }


def read_lint(path: Path | None) -> dict[str, object]:
    text = read_text(path)
    if text is None:
        return {"status": "missing", "detail": "lint 文本报告不存在"}
    lines = [ln for ln in text.splitlines() if ln.strip()]
    if not lines:
        return {"status": "unknown", "detail": "lint 报告为空"}
    return {"status": "reported", "detail": lines[-1].strip()[:200]}


def gradle_metadata(root: Path) -> dict[str, str]:
    """只从构建脚本里读版本号/包名，避免依赖 aapt。"""
    out: dict[str, str] = {}
    gradle = read_text(root / "app" / "build.gradle.kts") or ""
    for key, pattern in (
        ("package", r'applicationId\s*=\s*"([^"]+)"'),
        ("version", r'versionName\s*=\s*"([^"]+)"'),
        ("compile_sdk", r"compileSdk\s*=\s*(\d+)"),
        ("min_sdk", r"minSdk\s*=\s*(\d+)"),
        ("target_sdk", r"targetSdk\s*=\s*(\d+)"),
    ):
        m = re.search(pattern, gradle)
        if m:
            out[key] = m.group(1)
    return out


def display_path(root: Path, path: Path | None) -> str | None:
    """仓库内路径用相对路径；仓库外只留文件名，避免把本机绝对路径写进证据。"""
    if path is None:
        return None
    try:
        resolved = path.resolve()
    except OSError:
        return path.name
    try:
        return str(resolved.relative_to(root))
    except ValueError:
        return f"<external>/{path.name}"


def apk_facts(root: Path, path: Path | None) -> dict[str, object] | None:
    if path is None or not path.is_file():
        return None
    data = path.read_bytes()
    return {
        "path": display_path(root, path),
        "bytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }


def main() -> int:
    ap = argparse.ArgumentParser(
        description="采集构建/测试/启动证据为 JSON（缺失记为 unknown，不编造成功）"
    )
    ap.add_argument("--root", default=str(ROOT), help="工程根（默认脚本上级目录）")
    ap.add_argument("--build-log", default=None, help="Gradle 构建日志")
    ap.add_argument("--launch-report", default=None, help="adb am start -W 输出文本")
    ap.add_argument("--jvm-results", default=None, help="JVM 单测 JUnit XML 目录")
    ap.add_argument("--instrumented-results", default=None, help="仪器测试 JUnit XML 目录")
    ap.add_argument("--lint-report", default=None, help="lint 文本报告")
    ap.add_argument("--apk", default=None, help="APK 路径")
    ap.add_argument("--environment-label", default=None, help="构建环境标签（可选，默认不采集）")
    ap.add_argument("--output", default=None, help=f"输出 JSON（默认 {DEFAULT_OUTPUT.relative_to(ROOT)}）")
    args = ap.parse_args()

    root = Path(args.root).resolve()
    if not (root / "app").is_dir():
        print(f"[FAIL] 工程根无效: {root}", file=sys.stderr)
        return 1

    build_log = Path(args.build_log) if args.build_log else (
        find_first(root, BUILD_LOG_CANDIDATES) or discover(root, "*build*.log")
    )
    launch_report = Path(args.launch_report) if args.launch_report else (
        find_first(root, LAUNCH_CANDIDATES) or discover(root, "*launch*.txt")
    )
    jvm_dir = Path(args.jvm_results) if args.jvm_results else root / "app/build/test-results/testDebugUnitTest"
    inst_dir = Path(args.instrumented_results) if args.instrumented_results else (
        root / "app/build/outputs/androidTest-results/connected"
    )
    lint_path = Path(args.lint_report) if args.lint_report else (
        root / "app/build/intermediates/lint_intermediate_text_report/debug/lintReportDebug/lint-results-debug.txt"
    )
    apk_path = Path(args.apk) if args.apk else root / "app/build/outputs/apk/debug/app-debug.apk"

    build_text = read_text(build_log)
    launch_text = read_text(launch_report)

    evidence: dict[str, object] = {
        "schema": "leavehome-verification/2",
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "project": gradle_metadata(root),
        "environment_label": args.environment_label,
        "build": {
            **classify_build(build_text),
            "source": display_path(root, build_log),
            "excerpt": scrub(build_text) if build_text else None,
        },
        "launch": {
            **classify_launch(launch_text),
            "source": display_path(root, launch_report),
            "excerpt": scrub(launch_text) if launch_text else None,
        },
        "jvm_tests": parse_suites(jvm_dir),
        "instrumented_tests": parse_suites(inst_dir),
        "lint": read_lint(lint_path),
        "apk": apk_facts(root, apk_path),
        "unverified": [
            "物理离家检测（真实 Wi-Fi 回调与 GMS 围栏投递）",
            "HyperOS/省电策略下的后台驻留与重启恢复",
            "真机锁屏与提示音/振动",
            "电量消耗与 24 小时稳定性",
        ],
        "notes": [
            "本文件只汇总本机实际存在的证据；status=missing/unknown 表示未验证，不是通过。",
            "文本摘录已脱敏（MAC/坐标/绝对路径/疑似口令）。",
        ],
    }

    # 任何非绿状态都在 notes 里点名，避免读者误读
    for key in ("build", "launch", "jvm_tests", "instrumented_tests", "lint"):
        section = evidence[key]
        status = section.get("status") if isinstance(section, dict) else None
        if status in ("failed", "not-green", "unknown"):
            evidence["notes"].append(f"{key}: {status} — {section.get('detail','')}")

    out = Path(args.output) if args.output else DEFAULT_OUTPUT
    if not out.is_absolute():
        out = root / out
    try:
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except OSError as exc:
        print(f"[FAIL] 无法写入 {out}: {exc}", file=sys.stderr)
        return 1

    rel = display_path(root, out)
    print(f"已写入: {rel}")
    summary = {
        k: (v.get("status") if isinstance(v, dict) else v)
        for k, v in evidence.items()
        if k in ("build", "launch", "jvm_tests", "instrumented_tests", "lint")
    }
    print(json.dumps({"status": summary, "apk": bool(evidence["apk"])}, ensure_ascii=False, indent=2))
    print("提示: status=missing/unknown 不等于通过；请查看 JSON 中 notes。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
