#!/usr/bin/env python3
"""离家提醒 · JVM 单测结果门禁 (verify_results.py)

读取 Gradle 生成的 JUnit XML（app/build/test-results/**/*.xml），判定：
  * 至少存在一份报告（没有报告 = 失败，绝不当作成功）
  * TaskRulesTest 与 MonitorStateMachineTest 均已执行且用例数 > 0
  * 全部用例 failures=0 errors=0 skipped=0
  * 若核心测试类名与预期不同，按目录 discover 所有“监测业务类”测试作为替代，
    并要求它们同样非空且全绿（替代关系会打印出来，不静默降级）

用法:
    python3 scripts/verify_results.py app/build/test-results/testDebugUnitTest
    python3 scripts/verify_results.py app/build/test-results            # 目录递归
    python3 scripts/verify_results.py --require TaskRulesTest --require MonitorStateMachineTest out/xml
    python3 scripts/verify_results.py --list out/xml                   # 只列出发现的用例

退出码: 0 = 通过; 1 = 不通过（缺报告/缺必需类/有失败或跳过）
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_REQUIRED = ["TaskRulesTest", "MonitorStateMachineTest"]
# 监测业务相关测试类的发现模式（核心代理类名漂移时的兜底）
MONITOR_PATTERNS = [
    r"Monitor.*Test$",
    r".*Reducer.*Test$",
    r".*StateMachine.*Test$",
    r".*Occurrence.*Test$",
    r".*TaskRules.*Test$",
]


@dataclass
class Case:
    classname: str
    name: str
    outcome: str  # passed | failure | error | skipped
    detail: str = ""


@dataclass
class Suite:
    name: str
    file: Path
    cases: list[Case] = field(default_factory=list)

    @property
    def counts(self) -> dict[str, int]:
        out = {"passed": 0, "failure": 0, "error": 0, "skipped": 0}
        for c in self.cases:
            out[c.outcome] = out.get(c.outcome, 0) + 1
        return out


def simple(classname: str) -> str:
    return classname.rsplit(".", 1)[-1].split("$")[-1]


def parse_file(path: Path) -> tuple[list[Suite], list[str]]:
    problems: list[str] = []
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as exc:
        return [], [f"{path}: XML 解析失败 ({exc})"]
    suites: list[Suite] = []
    nodes = [root] if root.tag == "testsuite" else root.findall(".//testsuite")
    if root.tag not in ("testsuite", "testsuites"):
        problems.append(f"{path}: 根节点不是 testsuite/testsuites（{root.tag}）")
    for node in nodes:
        suite_name = node.get("name") or ""
        cases: list[Case] = []
        for tc in node.findall("testcase"):
            classname = tc.get("classname") or suite_name
            name = tc.get("name") or "?"
            outcome, detail = "passed", ""
            if tc.find("failure") is not None:
                outcome, detail = "failure", (tc.findtext("failure") or "").strip()[:200]
            elif tc.find("error") is not None:
                outcome, detail = "error", (tc.findtext("error") or "").strip()[:200]
            elif tc.find("skipped") is not None:
                outcome, detail = "skipped", (tc.findtext("skipped") or "no reason").strip()[:120]
            elif (tc.get("status") or "") == "notrun":
                outcome, detail = "skipped", "status=notrun"
            cases.append(Case(classname, name, outcome, detail))
        declared = node.get("tests")
        if declared and declared.isdigit() and int(declared) != len(cases):
            problems.append(
                f"{path.name}: 套件 {suite_name or '?'} 声明 {declared} 个用例，"
                f"实际只解析到 {len(cases)} 个（报告被截断或格式异常）"
            )
        if cases:
            # Android instrumentation can put all classes in one XML testsuite.
            # Count and require the actual testcase classname, never the whole XML for each class.
            groups: dict[str, list[Case]] = {}
            for case in cases:
                groups.setdefault(case.classname, []).append(case)
            suites.extend(Suite(name, path, entries) for name, entries in groups.items())
        elif declared:
            suites.append(Suite(suite_name, path, []))
    return suites, problems


def collect(paths: list[Path]) -> tuple[list[Suite], list[str], list[str]]:
    xml_files: list[Path] = []
    missing: list[str] = []
    for p in paths:
        if p.is_dir():
            xml_files.extend(sorted(p.rglob("TEST-*.xml")))
            xml_files.extend(sorted(x for x in p.rglob("*.xml") if not x.name.startswith("TEST-")))
        elif p.is_file():
            xml_files.append(p)
        else:
            missing.append(str(p))
    xml_files = sorted({x.resolve() for x in xml_files})
    suites: list[Suite] = []
    problems: list[str] = []
    for f in xml_files:
        s, p = parse_file(f)
        suites.extend(s)
        problems.extend(p)
    return suites, problems, missing


def match_suite(suites: list[Suite], required: str) -> list[Suite]:
    return [s for s in suites if any(simple(c.classname) == required or c.classname == required for c in s.cases)]


def discover_monitor_suites(suites: list[Suite]) -> list[Suite]:
    pats = [re.compile(p) for p in MONITOR_PATTERNS]
    out = []
    for s in suites:
        names = {simple(c.classname) for c in s.cases} or {simple(s.name)}
        if any(p.match(n) for n in names for p in pats):
            out.append(s)
    return out


def main() -> int:
    ap = argparse.ArgumentParser(description="JUnit XML 结果门禁")
    ap.add_argument("paths", nargs="*", default=[], help="XML 文件或包含 test-results 的目录")
    ap.add_argument("--require", action="append", default=None, help="必须非空且全绿的测试类简单名（可重复）")
    ap.add_argument("--list", action="store_true", help="只打印发现的用例，不做判定")
    ap.add_argument("--min-tests", type=int, default=1, help="每份必需测试类的最少用例数（默认 1）")
    args = ap.parse_args()

    required = args.require or DEFAULT_REQUIRED
    paths = [Path(p) for p in (args.paths or ["app/build/test-results"])]
    suites, problems, missing = collect(paths)

    if args.list:
        if not suites:
            print("未发现任何 JUnit XML 报告")
            return 1
        for s in suites:
            c = s.counts
            print(f"{s.name or s.file.name}: total={len(s.cases)} pass={c['passed']} fail={c['failure']} err={c['error']} skip={c['skipped']}")
            for case in s.cases:
                print(f"  [{case.outcome}] {case.classname}#{case.name}")
        return 0

    failures: list[str] = []
    notes: list[str] = []

    if missing:
        failures.append("路径不存在: " + ", ".join(missing))
    if problems:
        failures.extend(problems)
    if not suites:
        failures.append(
            "未找到任何 JUnit XML 报告（" + ", ".join(str(p) for p in paths) + "）"
            "—— 未执行测试不等于通过"
        )

    print("== 发现的测试套件 ==")
    for s in suites:
        c = s.counts
        print(f"  {s.name or s.file.name}: total={len(s.cases)} pass={c['passed']} fail={c['failure']} err={c['error']} skip={c['skipped']}  ({s.file.name})")
    if not suites:
        print("  （无）")
    print()

    totals = {"passed": 0, "failure": 0, "error": 0, "skipped": 0}
    for s in suites:
        for k, v in s.counts.items():
            totals[k] = totals.get(k, 0) + v

    print("== 必需测试类 ==")
    substituted: set[str] = set()
    for req in required:
        matched = match_suite(suites, req)
        count = sum(len(s.cases) for s in matched)
        if matched and count >= args.min_tests:
            bad = [c for s in matched for c in s.cases if c.outcome in ("failure", "error", "skipped")]
            if bad:
                failures.append(f"{req}: {len(bad)} 个非绿用例（" + ", ".join(f"{c.name}:{c.outcome}" for c in bad[:5]) + "）")
                print(f"  [FAIL] {req}: 命中 {len(matched)} 套件 / {count} 用例，含非绿用例")
            else:
                print(f"  [PASS] {req}: 命中 {len(matched)} 套件 / {count} 用例，全绿")
        else:
            alt = discover_monitor_suites(suites)
            alt = [s for s in alt if s not in matched]
            # 已被其它必需类覆盖的套件不算“替代”
            alt = [
                s
                for s in alt
                if not any(
                    simple(c.classname) in required or simple(c.classname) == req
                    for c in s.cases
                )
            ]
            alt_count = sum(len(s.cases) for s in alt)
            if alt and alt_count >= args.min_tests:
                names = sorted({simple(c.classname) for s in alt for c in s.cases})
                bad = [c for s in alt for c in s.cases if c.outcome in ("failure", "error", "skipped")]
                substituted.add(req)
                if bad:
                    failures.append(f"{req} 未找到，替代监测类 {names} 含非绿用例: " + ", ".join(f"{c.name}:{c.outcome}" for c in bad[:5]))
                    print(f"  [FAIL] {req}: 未找到；替代类 {names} 含非绿用例")
                else:
                    print(f"  [PASS] {req}: 类名未命中，改用目录 discover 的监测类 {names}（{alt_count} 用例全绿）")
            else:
                failures.append(f"{req}: 报告中没有任何该类用例（测试未执行或类名不符，且无可替代的监测业务类）")
                print(f"  [FAIL] {req}: 无对应用例")

    print()
    print("== 总计 ==")
    print(f"  total={sum(totals.values())} pass={totals['passed']} fail={totals['failure']} err={totals['error']} skip={totals['skipped']}")
    if totals["failure"] or totals["error"]:
        failures.append(f"存在失败用例: failure={totals['failure']} error={totals['error']}")
    if totals["skipped"]:
        failures.append(f"存在被跳过用例: skipped={totals['skipped']}（门禁要求 0 skipped）")

    for f in failures:
        print(f"[FAIL] {f}")
    if substituted:
        notes.append("替代类: " + ", ".join(sorted(substituted)))
    for n in notes:
        print(f"[NOTE] {n}")

    print()
    print("GATE: " + ("FAIL" if failures else "PASS"))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
