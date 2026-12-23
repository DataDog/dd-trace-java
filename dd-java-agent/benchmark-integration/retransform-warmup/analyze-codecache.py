"""Code-cache occupancy around the trigger, from a run's JFR recording.

Usage: python3 analyze-codecache.py OUT_DIR NAME JFR_TOOL TRIGGER_SECONDS

For each code heap: used before the trigger (median over the 20 s before), the peak after it and
the headroom left at that peak; plus deoptimizations in the 10 s after the trigger, and any
CodeCacheFull events. When the code cache fills, HotSpot stops compiling and the application keeps
running whatever code it is left with.
"""
import json
import re
import statistics
import subprocess
import sys
import datetime as dt
from collections import defaultdict

out, name, jfr, trigger = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])

raw = subprocess.run(
    [jfr, "print", "--json", "--events",
     "jdk.CodeCacheStatistics,jdk.CodeCacheFull,jdk.Deoptimization,jdk.JVMInformation",
     f"{out}/{name}.jfr"],
    capture_output=True, text=True, check=True).stdout
events = json.loads(raw)["recording"]["events"]


def parse(s):
    m = re.match(r"(.*T\d\d:\d\d:\d\d)(?:\.(\d+))?(.*)$", s)
    frac = (m.group(2) or "0")[:6].ljust(6, "0")
    return dt.datetime.fromisoformat(f"{m.group(1)}.{frac}{m.group(3)}")


def number(v):
    return int(v, 16) if isinstance(v, str) and v.startswith("0x") else int(v)


jvm_start = next(parse(e["values"]["jvmStartTime"]) for e in events if e["type"] == "jdk.JVMInformation")
used = defaultdict(list)  # heap -> [(uptime s, used bytes, reserved bytes)]
full_events = []
deopts_after = 0
for e in events:
    if e["type"] == "jdk.JVMInformation":
        continue
    v = e["values"]
    up = (parse(v["startTime"]) - jvm_start).total_seconds()
    if e["type"] == "jdk.CodeCacheStatistics":
        reserved = number(v["reservedTopAddress"]) - number(v["startAddress"])
        used[v["codeBlobType"]].append((up, reserved - number(v["unallocatedCapacity"]), reserved))
    elif e["type"] == "jdk.CodeCacheFull":
        full_events.append((up, v.get("codeBlobType")))
    elif e["type"] == "jdk.Deoptimization" and trigger <= up < trigger + 10:
        deopts_after += 1

mb = 1024 * 1024
print(f"{name}: code cache around the {trigger} s trigger")
for heap, samples in sorted(used.items()):
    before = [u for up, u, _ in samples if trigger - 20 <= up < trigger]
    after = [(u, r) for up, u, r in samples if up >= trigger]
    if not before or not after:
        print(f"  {heap}: not enough samples")
        continue
    peak, reserved = max(after)
    print(f"  {heap}: {statistics.median(before) / mb:.1f} MB before, peak {peak / mb:.1f} MB after "
          f"(of {reserved / mb:.0f} MB, {100 * peak / reserved:.0f}% full)")
print(f"  deoptimizations in the 10 s after the trigger: {deopts_after}")
if full_events:
    print(f"  CODE CACHE FULL: {len(full_events)} event(s), first at {full_events[0][0]:.1f} s"
          f" ({full_events[0][1]}); compilation stops when it fills")
else:
    print("  no CodeCacheFull events")
