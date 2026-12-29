"""给 agent_result.json 评分：python score.py agent_result.json。工具和参数都对才算通过。"""
import json
import re
import statistics
import sys

from cases import DEV, HELD, NEW, NEW_HELD
from when import parse

EXPECTED = dict(DEV + HELD + NEW + NEW_HELD)


def argument(want, got, said):
    if isinstance(want, bool):
        return got is want or str(got).lower() == str(want).lower()
    if isinstance(want, tuple):
        allowed = want[0].split("|")
        # 照抄原话时，还要能换算成正确的时间才算对
        return bool(re.search(want[1], str(got))) and parse(allowed[0], str(got)) in allowed if said else str(got).strip() in allowed
    return bool(re.search(want, str(got)))


def match(want, calls, said, tools_only):
    left = list(calls)
    for tool, args in want:
        hit = next((c for c in left if c["tool"] == tool and (tools_only or all(k in c["args"] and argument(v, c["args"][k], said) for k, v in args.items()))), None)
        if hit is None:
            return False
        left.remove(hit)
    return not left


sys.stdout.reconfigure(encoding="utf-8")
for run in json.load(open(sys.argv[1], encoding="utf-8")):
    said = run["name"].startswith("said")
    good = right_tool = 0
    print(f"== {run['name']}")
    for a in run["answers"]:
        wants = EXPECTED[a["q"]]
        ok = "error" not in a and any(match(w, a["calls"], said, False) for w in wants)
        tool = "error" not in a and any(match(w, a["calls"], said, True) for w in wants)
        good += ok
        right_tool += tool
        if not ok:
            calls = "；".join(f"{c['tool']}{json.dumps(c['args'], ensure_ascii=False)}" for c in a["calls"]) or "没有调用"
            print(f"  ✗ {a['q']} → {calls} {a.get('error', '')[:120]} | {a.get('text', '').strip()[:50]!r}")
    n = len(run["answers"])
    first = [a["firstMs"] for a in run["answers"] if "firstMs" in a]
    print(f"  全对 {good}/{n} = {good / n:.0%}，工具选对 {right_tool}/{n} = {right_tool / n:.0%}；"
          f"第一步中位数 {statistics.median(first) / 1000:.1f} 秒，全程中位数 {statistics.median(a['ms'] for a in run['answers']) / 1000:.1f} 秒")
