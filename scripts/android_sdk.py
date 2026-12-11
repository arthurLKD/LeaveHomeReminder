#!/usr/bin/env python3
"""Android SDK / build-tools 定位（只读；绝不执行 local.properties）。

解析顺序（先命中先用）:

  SDK 根目录
    1. --sdk <dir>（显式指定，必须存在，否则直接报错）
    2. $ANDROID_HOME
    3. $ANDROID_SDK_ROOT
    4. local.properties 里的 sdk.dir（按 Java properties 语法*读取*，不 source、不执行、
       不做变量展开；该文件属于本机配置，不入版本库）
    5. 常见安装位置（~/Android/Sdk、~/Library/Android/sdk、/usr/local/lib/android/sdk、
       /opt/android-sdk）——仅作为提示，找不到不算错误

  build-tools
    固定使用 36.0.0（与 compileSdk 36 / AGP 9.0.1 对齐）。--build-tools 可以给
    版本号（如 36.0.0）或完整的 build-tools 目录；显式给目录时必须含 aapt。
    未命中 36.0.0 时明确失败并列出已安装版本，绝不静默换用其它版本。

用法:
    python3 scripts/android_sdk.py sdk [--sdk DIR] [--project-root DIR]
    python3 scripts/android_sdk.py build-tools [--build-tools DIR|VER] [--sdk DIR]
    python3 scripts/android_sdk.py check --json

退出码: 0 = 解析成功; 2 = 缺少/不匹配（消息在 stderr）
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
from pathlib import Path

BUILD_TOOLS_VERSION = "36.0.0"
LOCAL_PROPERTIES = "local.properties"
COMMON_SDK_DIRS = (
    "~/Android/Sdk",
    "~/Library/Android/sdk",
    "/usr/local/lib/android/sdk",
    "/opt/android-sdk",
)
VERSION_RE = re.compile(r"^\d+(?:\.\d+){1,2}$")


class ToolchainError(RuntimeError):
    """SDK / build-tools 无法按公开规则确定（调用方必须如实报告，不得猜）。"""


def _unescape_property(value: str) -> str:
    """按 Java .properties 规则解码转义；只做字符串解码，不做任何求值。"""
    out: list[str] = []
    i = 0
    while i < len(value):
        ch = value[i]
        if ch == "\\" and i + 1 < len(value):
            nxt = value[i + 1]
            if nxt == "u" and i + 5 < len(value):
                try:
                    out.append(chr(int(value[i + 2 : i + 6], 16)))
                    i += 6
                    continue
                except ValueError:
                    pass
            out.append({"t": "\t", "n": "\n", "r": "\r"}.get(nxt, nxt))
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _split_property(line: str) -> tuple[str, str] | None:
    """在第一个非转义的 '=' 或 ':' 处切分 key/value。"""
    escaped = False
    for idx, ch in enumerate(line):
        if escaped:
            escaped = False
            continue
        if ch == "\\":
            escaped = True
            continue
        if ch in "=:":
            return line[:idx].strip(), line[idx + 1 :].strip()
    return None


def read_local_properties_sdk_dir(path: Path) -> str | None:
    """读取 local.properties 的 sdk.dir。纯文本解析：不 source、不执行、不展开 $VAR。"""
    if not path.is_file():
        return None
    try:
        raw = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    for raw_line in raw.splitlines():
        line = raw_line.strip()
        if not line or line[0] in "#!":
            continue
        pair = _split_property(line)
        if pair is None:
            continue
        key, value = pair
        if key != "sdk.dir":
            continue
        value = _unescape_property(value)
        if value:
            return value
    return None


def sdk_roots(explicit: str | os.PathLike[str] | None, project_root: Path) -> list[tuple[str, Path]]:
    """返回 [(来源说明, 路径)]；explicit 无效时抛 ToolchainError。"""
    found: list[tuple[str, Path]] = []
    if explicit:
        path = Path(explicit).expanduser()
        if not path.is_dir():
            raise ToolchainError(f"--sdk 指向的目录不存在: {path}")
        return [("--sdk", path.resolve())]
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(var)
        if value:
            path = Path(value).expanduser()
            if path.is_dir():
                found.append((f"${var}", path.resolve()))
    declared = read_local_properties_sdk_dir(project_root / LOCAL_PROPERTIES)
    if declared:
        path = Path(declared).expanduser()
        if path.is_dir():
            found.append((f"{LOCAL_PROPERTIES} sdk.dir", path.resolve()))
    for item in COMMON_SDK_DIRS:
        path = Path(item).expanduser()
        if path.is_dir():
            found.append((f"常见位置 {item}", path.resolve()))
    # 去重，保留首次来源
    seen: set[Path] = set()
    unique: list[tuple[str, Path]] = []
    for source, path in found:
        if path in seen:
            continue
        seen.add(path)
        unique.append((source, path))
    return unique


def resolve_sdk_root(
    explicit: str | None = None, project_root: Path | None = None
) -> tuple[Path, str]:
    root = (project_root or Path(__file__).resolve().parents[1]).resolve()
    candidates = sdk_roots(explicit, root)
    if not candidates:
        raise ToolchainError(
            "找不到 Android SDK。请用 --sdk 指定，或设置 ANDROID_HOME/ANDROID_SDK_ROOT，"
            f"或在本机创建 {LOCAL_PROPERTIES} 写入 sdk.dir=<SDK 路径>（模板见 "
            "local.properties.template）。脚本不会替你猜路径。"
        )
    return candidates[0][1], candidates[0][0]


def _installed_build_tools(sdk_root: Path) -> list[str]:
    base = sdk_root / "build-tools"
    if not base.is_dir():
        return []
    return sorted(p.name for p in base.iterdir() if p.is_dir())


def resolve_build_tools(
    build_tools: str | None = None,
    sdk: str | None = None,
    version: str = BUILD_TOOLS_VERSION,
    project_root: Path | None = None,
    require_aapt: bool = True,
) -> tuple[Path, str]:
    """返回 (build-tools 目录, 来源说明)。

    require_aapt=True（默认）：目录必须存在且含 aapt，否则抛 ToolchainError。
    require_aapt=False：允许“目录存在但工具不全”，交给调用方按 --allow-missing-tools
    的规则记 SKIP（仍拒绝完全不存在的路径，避免凭空造出一个目录）。
    """
    if build_tools:
        candidate = Path(build_tools).expanduser()
        if candidate.is_dir():
            if (candidate / "aapt").is_file() or not require_aapt:
                return candidate.resolve(), "--build-tools 目录"
            raise ToolchainError(
                f"build-tools 目录 {candidate} 缺少 aapt"
                f"（sdkmanager 'build-tools;{candidate.name}' 重新安装，或用 --allow-missing-tools 显式降级）"
            )
        if VERSION_RE.match(build_tools):
            version = build_tools
        else:
            raise ToolchainError(
                f"--build-tools 既不是已存在的目录，也不是版本号: {build_tools!r}"
            )
    sdk_root, source = resolve_sdk_root(sdk, project_root)
    target = sdk_root / "build-tools" / version
    if (target / "aapt").is_file() or (target.is_dir() and not require_aapt):
        return target.resolve(), f"{source} → build-tools/{version}"
    installed = _installed_build_tools(sdk_root)
    detail = ", ".join(installed) if installed else "（无）"
    hint = "" if not target.is_dir() else "（目录存在但缺少 aapt，安装不完整）"
    raise ToolchainError(
        f"{sdk_root} 下没有可用的 build-tools;{version}{hint}，缺少 {target / 'aapt'}。"
        f"已安装: {detail}。安装: sdkmanager 'build-tools;{version}'；"
        "本门禁不降级到其它版本。"
    )


def describe(project_root: Path | None = None) -> dict[str, object]:
    root = (project_root or Path(__file__).resolve().parents[1]).resolve()
    info: dict[str, object] = {
        "expected_build_tools": BUILD_TOOLS_VERSION,
        "sdk_candidates": [],
        "sdk_root": None,
        "sdk_source": None,
        "build_tools": None,
        "build_tools_source": None,
        "error": None,
    }
    try:
        candidates = sdk_roots(None, root)
    except ToolchainError as exc:  # pragma: no cover - explicit 未传时不会发生
        candidates = []
        info["error"] = str(exc)
    info["sdk_candidates"] = [{"source": s, "path": str(p)} for s, p in candidates]
    try:
        sdk_root, source = resolve_sdk_root(None, root)
        info["sdk_root"] = str(sdk_root)
        info["sdk_source"] = source
        info["installed_build_tools"] = _installed_build_tools(sdk_root)
        tools, tsource = resolve_build_tools(None, None, BUILD_TOOLS_VERSION, root)
        info["build_tools"] = str(tools)
        info["build_tools_source"] = tsource
    except ToolchainError as exc:
        info["error"] = str(exc)
    return info


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        description="定位 Android SDK 与 build-tools（只读；不执行 local.properties）"
    )
    sub = ap.add_subparsers(dest="command", required=True)

    p_sdk = sub.add_parser("sdk", help="打印 SDK 根目录")
    p_sdk.add_argument("--sdk", default=None, help="显式 SDK 目录（优先于环境变量）")
    p_sdk.add_argument("--project-root", default=None)

    p_bt = sub.add_parser("build-tools", help="打印 build-tools 目录")
    p_bt.add_argument("--build-tools", default=None, help="build-tools 目录或版本号")
    p_bt.add_argument("--sdk", default=None, help="显式 SDK 目录")
    p_bt.add_argument("--version", default=BUILD_TOOLS_VERSION)
    p_bt.add_argument("--project-root", default=None)

    p_check = sub.add_parser("check", help="以 JSON 汇报解析过程与结果")
    p_check.add_argument("--json", action="store_true", help="输出 JSON（默认即 JSON）")
    p_check.add_argument("--project-root", default=None)
    return ap


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    root = Path(args.project_root).resolve() if getattr(args, "project_root", None) else None
    try:
        if args.command == "sdk":
            path, source = resolve_sdk_root(args.sdk, root)
            print(path)
            print(f"来源: {source}", file=sys.stderr)
            return 0
        if args.command == "build-tools":
            path, source = resolve_build_tools(
                args.build_tools, args.sdk, args.version, root
            )
            print(path)
            print(f"来源: {source}", file=sys.stderr)
            return 0
        info = describe(root)
        print(json.dumps(info, ensure_ascii=False, indent=2))
        return 0 if not info["error"] else 2
    except ToolchainError as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
