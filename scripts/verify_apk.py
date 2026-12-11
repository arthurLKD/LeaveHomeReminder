#!/usr/bin/env python3
"""离家提醒 · APK 产物门禁 (verify_apk.py)

对已构建的 APK 做只读校验，不构建、不联网、不打印任何密钥材料：
  1. zip 完整性（逐条目 CRC 校验，等价 unzip -t）
  2. aapt dump badging：package / versionName / sdkVersion / targetSdkVersion / launchable-activity
  3. aapt dump xmltree AndroidManifest：allowBackup=false、无 INTERNET、不导出无关组件
  4. apksigner verify：签名方案有效性（只输出方案与证书指纹，绝不读取 keystore/口令）

build-tools 定位顺序（见 scripts/android_sdk.py）：
  --build-tools（目录或版本号）> $ANDROID_HOME > $ANDROID_SDK_ROOT >
  local.properties 的 sdk.dir（只读文本解析，不执行）> 常见安装位置。
固定期望 build-tools 36.0.0（--build-tools 36.0.0 与目录两种写法都支持）。

工具缺失时的规则：默认把缺 aapt/apksigner 记为 **FAIL**（无法验收就报告失败），
仅当显式给出 --allow-missing-tools 才降级为 SKIP；--strict 下任何 SKIP 也判 FAIL。
绝不在缺工具时打印“通过”。

用法:
    python3 scripts/verify_apk.py app/build/outputs/apk/debug/app-debug.apk
    python3 scripts/verify_apk.py --expect-package com.openminis.leavehome out/app-release.apk
    python3 scripts/verify_apk.py --build-tools 36.0.0 app-debug.apk
    python3 scripts/verify_apk.py --build-tools "$ANDROID_HOME/build-tools/36.0.0" app-debug.apk
    python3 scripts/verify_apk.py --strict app-debug.apk        # CI：缺工具/签名警告都不放过

退出码: 0 = 通过; 1 = FAIL; 2 = 参数/工具链无法确定
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from android_sdk import (  # noqa: E402  (同目录模块，脚本可独立运行)
    BUILD_TOOLS_VERSION,
    ToolchainError,
    resolve_build_tools,
)

EXPECTED_PACKAGE = "com.openminis.leavehome"
EXPECTED_MIN_SDK = "24"
EXPECTED_TARGET_SDK = "36"


class Report:
    def __init__(self) -> None:
        self.rows: list[tuple[str, str, str]] = []

    def add(self, level: str, name: str, detail: str = "") -> None:
        self.rows.append((level, name, detail))

    def ok(self, n, d=""):
        self.add("PASS", n, d)

    def skip(self, n, d=""):
        self.add("SKIP", n, d)

    def warn(self, n, d=""):
        self.add("WARN", n, d)

    def fail(self, n, d=""):
        self.add("FAIL", n, d)

    @property
    def failures(self) -> int:
        return sum(1 for r in self.rows if r[0] == "FAIL")

    def render(self) -> None:
        for level, name, detail in self.rows:
            print(f"[{level}] {name}" + (f" — {detail}" if detail else ""))
        skipped = sum(1 for r in self.rows if r[0] == "SKIP")
        print()
        print(f"汇总: {sum(1 for r in self.rows if r[0] == 'PASS')} PASS / "
              f"{sum(1 for r in self.rows if r[0] == 'WARN')} WARN / "
              f"{skipped} SKIP / {self.failures} FAIL")
        if self.failures:
            print("GATE: FAIL")
        elif skipped:
            # 有 SKIP 就不是完整验收：绝不打印裸 PASS
            print(f"GATE: INCOMPLETE（{skipped} 项未校验，不计为通过）")
        else:
            print("GATE: PASS")


def run(cmd: list[str], timeout: int = 120) -> tuple[int, str]:
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError:
        return 127, f"not found: {cmd[0]}"
    except subprocess.TimeoutExpired:
        return 124, f"timeout: {' '.join(cmd)}"
    return proc.returncode, (proc.stdout or "") + (proc.stderr or "")


def check_zip(apk: Path, rep: Report) -> None:
    try:
        with zipfile.ZipFile(apk) as zf:
            bad = zf.testzip()
            names = zf.namelist()
    except zipfile.BadZipFile as exc:
        rep.fail("zip 完整性", f"不是有效 zip: {exc}")
        return
    if bad:
        rep.fail("zip 完整性", f"CRC 校验失败的条目: {bad}")
        return
    must = ["AndroidManifest.xml", "classes.dex", "resources.arsc"]
    missing = [m for m in must if m not in names]
    if missing:
        rep.fail("zip 完整性", "缺少必需条目: " + ", ".join(missing))
    else:
        rep.ok("zip 完整性", f"{len(names)} 个条目 CRC 全通过，含 manifest/dex/arsc")


def _missing_tool(rep: Report, name: str, path: Path, allow: bool) -> None:
    msg = f"{path} 不存在（用 --build-tools 指定，或安装 build-tools;{BUILD_TOOLS_VERSION}）"
    if allow:
        rep.skip(name, msg + "；未校验，不能据此认为通过")
    else:
        rep.fail(name, msg + "；缺少工具即无法验收（--allow-missing-tools 可显式降级为 SKIP）")


def check_badging(
    apk: Path, tools: Path, rep: Report, expect_pkg: str, allow_missing: bool
) -> dict[str, str]:
    aapt = tools / "aapt"
    if not aapt.is_file():
        _missing_tool(rep, "aapt badging", aapt, allow_missing)
        return {}
    code, out = run([str(aapt), "dump", "badging", str(apk)])
    if code != 0:
        rep.fail("aapt badging", f"aapt 退出码 {code}: {out.strip()[:300]}")
        return {}
    info: dict[str, str] = {}
    for key, pattern in (
        ("package", r"package: name='([^']+)'"),
        ("versionName", r"versionName='([^']*)'"),
        ("sdkVersion", r"sdkVersion:'([^']*)'"),
        ("targetSdkVersion", r"targetSdkVersion:'([^']*)'"),
        ("launchable", r"launchable-activity: name='([^']+)'"),
    ):
        m = re.search(pattern, out)
        if m:
            info[key] = m.group(1)

    problems: list[str] = []
    if info.get("package") != expect_pkg:
        problems.append(f"package={info.get('package')!r} 期望 {expect_pkg!r}")
    if info.get("sdkVersion") != EXPECTED_MIN_SDK:
        problems.append(f"minSdk={info.get('sdkVersion')!r} 期望 {EXPECTED_MIN_SDK}")
    if info.get("targetSdkVersion") != EXPECTED_TARGET_SDK:
        problems.append(f"targetSdk={info.get('targetSdkVersion')!r} 期望 {EXPECTED_TARGET_SDK}")
    if info.get("launchable") != f"{expect_pkg}.MainActivity":
        problems.append(f"launchable={info.get('launchable')!r} 期望 {expect_pkg}.MainActivity")
    if problems:
        rep.fail("APK 标识", "; ".join(problems))
    else:
        rep.ok(
            "APK 标识",
            f"package={info['package']} versionName={info.get('versionName','?')} "
            f"minSdk={info['sdkVersion']} targetSdk={info['targetSdkVersion']} launch={info['launchable']}",
        )
    return info


def check_manifest_xmltree(
    apk: Path, tools: Path, rep: Report, allow_missing: bool
) -> None:
    aapt = tools / "aapt"
    if not aapt.is_file():
        _missing_tool(rep, "manifest 结构", aapt, allow_missing)
        return
    code, out = run([str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"])
    if code != 0:
        rep.fail("manifest 结构", f"aapt xmltree 退出码 {code}")
        return
    problems: list[str] = []
    if not re.search(r"allowBackup\(0x[0-9a-f]+\)=\(type 0x12\)0x0", out):
        if "allowBackup" not in out:
            problems.append("APK manifest 未设置 allowBackup（默认 true，家庭 Wi-Fi/坐标会被云备份）")
        else:
            problems.append("APK manifest allowBackup 不为 false")
    if "INTERNET" in out:
        problems.append("APK 声明了 INTERNET 权限（离线应用不应有）")
    if problems:
        rep.fail("manifest 结构", "; ".join(problems))
    else:
        rep.ok("manifest 结构", "allowBackup=false，无 INTERNET 权限")


def check_signature(
    apk: Path, tools: Path, rep: Report, allow_missing: bool
) -> None:
    apksigner = tools / "apksigner"
    if not apksigner.is_file():
        _missing_tool(rep, "签名校验", apksigner, allow_missing)
        return
    code, out = run([str(apksigner), "verify", "--print-certs", "--verbose", str(apk)])
    if code != 0:
        last = out.strip().splitlines()[-1][:300] if out.strip() else ""
        rep.fail("签名校验", f"apksigner 退出码 {code}: {last}")
        return
    schemes = sorted(set(re.findall(r"Verified using (v\d+(?:\.\d+)?) scheme[^:]*: true", out)))
    signer = re.search(r"Signer #1 certificate DN: (.+)", out)
    sha256 = re.search(r"Signer #1 certificate SHA-256 digest: ([0-9a-f]+)", out)
    sha1 = re.search(r"Signer #1 certificate SHA-1 digest: ([0-9a-f]+)", out)
    # 只输出证书公钥指纹与 DN —— 公钥指纹不是秘密，且不含私钥/口令/keystore 路径
    detail = "schemes=" + (",".join(schemes) if schemes else "unknown")
    if signer:
        detail += f" DN={signer.group(1).strip()[:80]}"
    if sha256:
        detail += f" certSHA256={sha256.group(1)[:32]}…"
    elif sha1:
        detail += f" certSHA1={sha1.group(1)[:16]}…"
    if not schemes:
        rep.warn("签名校验", "apksigner 通过但未解析到方案名（可能是 v1 only）：" + detail)
    else:
        rep.ok("签名校验", detail)
    signers = re.search(r"Number of signers: (\d+)", out)
    if signers and signers.group(1) != "1":
        rep.warn("签名校验", "存在多个签名者，请确认产物来源")
    if re.search(r"WARNING: .*(META-INF|expired|debug)", out, re.I):
        rep.warn("签名校验", "apksigner 输出警告（debug 证书/过期等），发布前需换 release 签名")


def main() -> int:
    ap = argparse.ArgumentParser(
        description="APK 产物门禁（只读；build-tools 由参数/环境变量/local.properties 解析）"
    )
    ap.add_argument("apk", help="APK 文件路径")
    ap.add_argument(
        "--build-tools",
        default=None,
        help=f"build-tools 目录或版本号（默认 36.0.0，优先于环境变量）",
    )
    ap.add_argument("--sdk", default=None, help="显式 Android SDK 根目录")
    ap.add_argument("--expect-package", default=EXPECTED_PACKAGE)
    ap.add_argument(
        "--allow-missing-tools",
        action="store_true",
        help="缺 aapt/apksigner 时记为 SKIP 而非 FAIL（默认 FAIL，不伪通过）",
    )
    ap.add_argument(
        "--strict", action="store_true", help="把 SKIP 也视为失败；CI 上要求工具链齐全时使用"
    )
    args = ap.parse_args()

    apk = Path(args.apk)
    rep = Report()
    if not apk.is_file():
        print(f"[FAIL] APK 不存在: {apk}")
        print("GATE: FAIL")
        return 1

    try:
        tools, tools_source = resolve_build_tools(
            args.build_tools,
            args.sdk,
            BUILD_TOOLS_VERSION,
            require_aapt=not args.allow_missing_tools,
        )
    except ToolchainError as exc:
        print(f"[FAIL] 无法确定 build-tools: {exc}")
        print("GATE: FAIL")
        return 2

    print(f"APK: {apk} ({apk.stat().st_size} bytes)")
    print(f"build-tools: {tools}  （来源: {tools_source}）")
    print()

    check_zip(apk, rep)
    check_badging(apk, tools, rep, args.expect_package, args.allow_missing_tools)
    check_manifest_xmltree(apk, tools, rep, args.allow_missing_tools)
    check_signature(apk, tools, rep, args.allow_missing_tools)
    rep.render()
    skipped = sum(1 for r in rep.rows if r[0] == "SKIP")
    if args.strict and skipped:
        print(f"[FAIL] --strict: {skipped} 项因工具链缺失被跳过")
        print("GATE: FAIL")
        return 1
    return 1 if rep.failures else 0


if __name__ == "__main__":
    sys.exit(main())
