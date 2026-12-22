# Repeated work on hot paths

Checks #2, J8.

Tracing is repetitive, so work repeated per span or per trace adds up quickly. The focus is on
repeated work that allocates, not on pure CPU work like an extra `.equals()`.

## #2 Repeated work across calls

- **Flag:** work recomputed on every hot-path call for input that recurs (low cardinality), or
  that allocates each time:
  - string concatenation, case conversion, or formatting of values that don't change;
  - `Pattern.compile(...)` at a non-static site;
  - `String.format`, which parses the format string and allocates on every call;
  - resolving a setting on every call through the configuration provider (a `ConfigProvider`
    lookup, or a `Config` method that reads one) instead of a value resolved once. `Config.get()`
    and `InstrumenterConfig.get()` themselves return a singleton, and their getters usually return
    a field, so those reads are not a finding;
  - Java Streams (`stream()`, `parallelStream()`), which always allocate a `Spliterator` and
    pipeline objects.
- **Not when:**
  - the only fix proposed is memoization and the input has open cardinality, so a cache would
    rarely hit (see "Not when" on #3 in `memory.md`). Fixes that cache nothing (direct
    concatenation, a loop instead of a stream) still apply;
  - the cost is a buffer sized larger than its typical result: that is flagged once, by the
    pre-sizing line of "Heavier collection than needed" in `collections.md`;
  - the code is cold: startup, a one-time init, or a rare error path;
  - for Streams: the stream is inside a cache-miss body or a length-guarded error path that is
    shown to be cold (misses are rare, or the guard rarely trips). A miss handler that runs on
    most calls is a hot path.
- **Confidence / level:** flag-with-confidence. P3, raised for the per-span core.
- **Fix:** memoize (with a bound; see #3 in `memory.md`) or compute once: `static final Pattern`,
  resolve the setting once (at startup, in a `static final` field or the constructor) if it can't
  change for the holder's lifetime, keeping the live lookup for settings that can, use direct
  concatenation instead of `String.format`, and a plain `for` loop instead of a stream.
- **Why:** on JDK 17 (M1, 8 threads), plain loops allocate about 0 B/op, `stream()` allocates
  56–88 B/op, and `parallelStream()` 128–5,200 B/op depending on list size.
- **Example:** a per-trace path with a regex compiled on every call and a `String.format`. The
  format was also locale-dependent and put a comma decimal on the wire, which is a correctness bug
  for the correctness lens.
- **Locales and charsets:** overloads that use an implicit locale or charset are forbidden. Use
  `Strings.format(...)` for machine-readable formatting where `internal-api` is available,
  `Locale.ROOT` for case conversion and direct JDK formatting, and the protocol's charset (usually
  `StandardCharsets.UTF_8`) for byte conversions; when the JVM default really is intended, pass it
  explicitly or use a narrowly scoped `@SuppressForbidden`, with a comment explaining why.
  `Strings.format(...)` keeps `String.format`'s parsing and allocation costs, so it is not a fix
  for this check on a hot path.

## J8 Backtracking regex on external input

- **Flag:** a `java.util.regex` pattern whose match or search can take superlinear time, applied
  to input a user or another external party controls. Both conditions must hold. Superlinear
  shapes include nested or overlapping quantifiers such as `(a+)+`, an unanchored `.*` around a
  quantified group, and a single quantifier that `Matcher.find()` retries from every start
  position, such as `\s+$` over a long run of spaces (quadratic).
- **Not when:** the input is trusted (our own formatter's output, config written by the operator),
  the match is linear for this pattern and call (anchored with `^`, say, so `find()` fails at once
  from every start but the first, provided the match from that first start is itself linear), or
  an enforced length cap keeps the worst-case match within the path's latency budget.
- **Confidence / level:** flag-with-confidence. P2; P1 on a per-request AppSec or security-scan
  path (IAST Reporter, WAF), which runs regex on untrusted input on every request.
- **Fix:** RE2J (`com.google.re2j`, guaranteed linear time, no backreferences or lookaround),
  anchor or de-nest the pattern, or cap the input length low enough that the worst case stays
  within the latency budget.
- **Why:** this is a CPU, tail-latency and denial-of-service risk (ReDoS), not an allocation
  problem. It is separate from #2's compile-per-call.
