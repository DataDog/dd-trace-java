"""Estimates what stream fusion could save, from a JFR recording plus a scanStreams --tsv file.

Usage: python3 -I fusion_estimate.py recording.jfr scan.tsv [--jfr /path/to/jdk/bin/jfr]

Each CPU sample with java.util.stream frames is attributed to the application call site that
started the pipeline (the first non-JDK frame below the stream frames: class, method, line), and
joined with the scan's findings for that site. A sample counts as pipeline overhead when the frames
above that site, up to the leaf, are all JDK stream/collection plumbing; that is what fusion
removes. Samples in the user's own lambdas are reported separately and not counted as savings.

The result is an estimate, not a measurement: JFR's execution sampler sees Java frames only and a
few threads per period, so shares of samples are not shares of CPU. Treat it as a ranking and an
order of magnitude.
"""
import collections
import re
import subprocess
import sys

PLUMBING = re.compile(
    r'^(java\.util\.stream\.|java\.util\.(ArrayList|HashMap|LinkedHashMap|HashSet|Arrays|Spliterators|'
    r'AbstractList|Collections|ImmutableCollections|LinkedList|Iterator)[$.]|java\.util\.function\.|'
    r'java\.lang\.invoke\.|jdk\.internal\.)')
JDK = re.compile(r'^(java\.|javax\.|jdk\.|sun\.|com\.sun\.)')
FRAME = re.compile(r'^\s+([\w$.<>]+)\.([\w$<>]+)\(.*?\)\s+line:\s*(\d+)', re.M)


def samples(jfr_tool, path):
    out = subprocess.run([jfr_tool, 'print', '--events', 'jdk.ExecutionSample', '--stack-depth', '64', path],
                         capture_output=True, text=True, check=True).stdout
    for chunk in out.split('jdk.ExecutionSample')[1:]:
        yield [(m.group(1), m.group(2), int(m.group(3))) for m in FRAME.finditer(chunk)]


def load_scan(path):
    sites = {}
    with open(path) as f:
        header = f.readline().rstrip('\n').split('\t')
        for line in f:
            row = dict(zip(header, line.rstrip('\n').split('\t')))
            sites[(row['class'], row['method'], int(row['line']))] = row
    return sites


def main():
    args = sys.argv[1:]
    jfr_tool = 'jfr'
    if '--jfr' in args:
        i = args.index('--jfr')
        jfr_tool = args[i + 1]
        del args[i:i + 2]
    recording, scan_path = args
    sites = load_scan(scan_path)

    total = 0
    stream_samples = 0
    per_site = collections.defaultdict(lambda: [0, 0])  # site -> [overhead, lambda bodies]
    for frames in samples(jfr_tool, recording):
        if not frames:
            continue
        total += 1
        if not any(c.startswith('java.util.stream.') for c, _, _ in frames):
            continue
        stream_samples += 1
        # leaf first: find the first application frame below the stream frames
        seen_stream = False
        site = None
        overhead = True
        for cls, method, line in frames:
            if cls.startswith('java.util.stream.'):
                seen_stream = True
                continue
            if JDK.match(cls):
                if not PLUMBING.match(cls) and not seen_stream:
                    overhead = False
                continue
            if seen_stream:
                site = (cls, method, line)
                break
            overhead = False  # an application frame above the stream frames: a lambda body
        if site is None:
            continue
        per_site[site][0 if overhead else 1] += 1

    print(f'{total} samples, {stream_samples} with stream frames ({100 * stream_samples / max(total, 1):.1f}%).')
    print()
    rows = sorted(per_site.items(), key=lambda kv: -(kv[1][0] + kv[1][1]))
    fusable_overhead = 0
    print(f'{"site":70s} {"overhead":>9s} {"lambdas":>8s}  status')
    for (cls, method, line), (over, body) in rows[:30]:
        finding = None
        for delta in (0, -1, 1, -2, 2):  # the terminal's line can differ from the sampled call's
            finding = sites.get((cls, method, line + delta))
            if finding:
                break
        status = finding['status'] if finding else 'not in scan'
        if finding and finding['status'] == 'fusable':
            fusable_overhead += over
            status += ' ' + finding['detail']
        elif finding:
            unsupported = finding.get('unsupported') or ''
            status += f" ({unsupported or finding['reason']})"
        name = f'{cls}.{method}:{line}'
        print(f'{name[-70:]:70s} {100 * over / total:8.1f}% {100 * body / total:7.1f}%  {status}')
    for (cls, method, line), (over, _) in rows[30:]:
        finding = sites.get((cls, method, line))
        if finding and finding['status'] == 'fusable':
            fusable_overhead += over
    print()
    share = 100 * fusable_overhead / max(total, 1)
    print(f'Pipeline overhead at fusable sites: {share:.1f}% of samples.')
    print(f'Rough estimate of what fusion removes: {share * 0.5:.1f}% to {share:.1f}% of sampled CPU '
          f'(lambda bodies excluded; JFR sample share is not CPU share).')


if __name__ == '__main__':
    main()
