"""Joins the load timeline with JFR deoptimizations and compilations, per second of JVM uptime,
and prints a lost-work summary around the trigger.

Usage: python3 analyze.py OUT_DIR NAME JFR_TOOL TRIGGER_SECONDS

Writes OUT_DIR/NAME-timeline.csv. Lost work is the throughput missing against the steady state,
expressed as seconds at full speed. The steady state is the level before the trigger, or, for the
deferred and late-attach arms (uninstrumented before the trigger), the level over the last 30 s.
"""
import csv
import datetime as dt
import json
import re
import statistics
import subprocess
import sys
from collections import defaultdict

out, name, jfr, trigger = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])

raw = subprocess.run(
    [jfr, "print", "--json", "--events", "jdk.Deoptimization,jdk.Compilation,jdk.JVMInformation",
     f"{out}/{name}.jfr"],
    capture_output=True, text=True, check=True).stdout
events = json.loads(raw)["recording"]["events"]


def parse(s):
    # JFR prints e.g. 2026-12-01T12:34:56.123456789-05:00; keep microseconds and the offset
    m = re.match(r"(.*T\d\d:\d\d:\d\d)(?:\.(\d+))?(.*)$", s)
    frac = (m.group(2) or "0")[:6].ljust(6, "0")
    return dt.datetime.fromisoformat(f"{m.group(1)}.{frac}{m.group(3)}")


def seconds(duration):
    # ISO-8601 duration such as PT0.012345S
    m = re.match(r"PT(?:(\d+)M)?([\d.]+)S", duration)
    return (int(m.group(1) or 0) * 60 + float(m.group(2))) if m else 0.0


jvm_start = next(parse(e["values"]["jvmStartTime"]) for e in events if e["type"] == "jdk.JVMInformation")
deopts, compiles, compile_s = defaultdict(int), defaultdict(int), defaultdict(float)
for e in events:
    if e["type"] == "jdk.JVMInformation":
        continue
    sec = int((parse(e["values"]["startTime"]) - jvm_start).total_seconds())
    if e["type"] == "jdk.Deoptimization":
        deopts[sec] += 1
    else:
        compiles[sec] += 1
        compile_s[sec] += seconds(e["values"]["duration"])

# the load started when the app became ready; ps prints elapsed time as [[hh:]mm:]ss
parts = [float(p) for p in open(f"{out}/{name}-ready.txt").read().split()[-1].split(":")]
ready = sum(p * 60 ** i for i, p in enumerate(reversed(parts)))
rows = list(csv.DictReader(open(f"{out}/{name}-load.csv")))
timeline = []
with open(f"{out}/{name}-timeline.csv", "w", newline="") as f:
    w = csv.writer(f)
    w.writerow(["uptime_s", "requests", "p50_ms", "p99_ms", "max_ms", "deopts", "compiles", "compile_s"])
    for r in rows:
        up = int(round(ready)) + int(r["second"])
        timeline.append((up, int(r["requests"]), r["p99_ms"], r["max_ms"]))
        w.writerow([up, r["requests"], r["p50_ms"], r["p99_ms"], r["max_ms"], deopts[up], compiles[up],
                    round(compile_s[up], 3)])

before = statistics.median(req for up, req, _, _ in timeline if trigger - 20 <= up < trigger - 1)
# Steady state is the level before the trigger, except for the deferred and late-attach arms: they run
# uninstrumented before the trigger, so their steady state is the instrumented level at the end.
if name.startswith(("deferred", "late")):
    steady = statistics.median(req for up, req, _, _ in timeline[-30:])
else:
    steady = before
after = [(up, req, p99, mx) for up, req, p99, mx in timeline if up >= trigger]
worst = min(after, key=lambda t: t[1])
# recovered: the first second after the worst one that starts 5 seconds at 95% of steady state;
# counting lost work only up to there keeps later, unrelated noise out of it
recovered = None
for i, (up, _, _, _) in enumerate(after):
    window = after[i:i + 5]
    if up > worst[0] and len(window) == 5 and all(req >= 0.95 * steady for _, req, _, _ in window):
        recovered = up
        break
lost = sum(max(0, steady - req) for up, req, _, _ in after if recovered is None or up < recovered)
print(f"{name}: before {before / 1000:.1f}k req/s, worst {worst[1] / 1000:.1f}k req/s at {worst[0]} s "
      f"({100 * (worst[1] / before - 1):+.0f}%, p99 {worst[2]} ms, max {worst[3]} ms), "
      f"recovered to 95% of steady state ({steady / 1000:.1f}k) at {recovered} s, "
      f"lost work {lost / steady:.1f} s at full speed")
print(f"timeline: {out}/{name}-timeline.csv")
