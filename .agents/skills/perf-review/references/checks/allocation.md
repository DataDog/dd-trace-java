# Per-call and escaping allocation

Checks #1, #7, J1, J4, J16.

The tracer shares the application's heap. Extra allocation means more GC, and GC pauses raise the
application's tail latency. The JVM's escape analysis removes short-lived allocations, but only
while the object stays local. Once it is stored in a map, returned, captured by a lambda, or
passed to a call that is not inlined, it escapes and the allocation is real.

## #1 Per-call allocation on a hot path

- **Flag:** an allocation that runs per span (or more often) and does not stay local: it is
  retained, returned, captured, or passed across a boundary. Common shapes:
  - a defensive copy (`array.clone()`, `new ArrayList<>(other)`) between internal classes where we
    control every caller;
  - a capturing lambda (one that uses a local or `this`), which is a new object each time. Watch
    `map.computeIfAbsent(k, k -> compute())`: the lambda is allocated even on a cache hit, when it
    is never called;
  - `Optional` construction, or autoboxing outside the JVM's cache range (−128 to 127 for
    `Integer` and `Long`).
- **Not when:**
  - the allocation is needed for correctness (for example, per-request callbacks that fix a span
    leak). Cost nominates; correctness wins;
  - the copy is at a real trust boundary (public API, or input that really is mutable from
    outside);
  - the lambda captures nothing; a non-capturing lambda is a cached singleton.
- **Confidence / level:** flag-with-confidence when it is clearly per span and retained;
  flag-as-measure when its lifetime or escape is unclear. P3, or P1 if it is unbounded.
- **Fix:** reuse, dense or positional storage, or move the work off the hot path. For the shapes
  above: return a read-only view or agree not to mutate; call `get` first and `computeIfAbsent`
  only on a miss; use null checks, primitive returns or fixed-arity overloads.

## #7 Escape analysis defeated by a refactor

- **Flag:** a change that makes a previously local object escape (stored, returned, captured by a
  closure, or passed to a virtual call that is not inlined), so a hot path now allocates.
- **Not when:** the object never leaves the method and every call it is passed to is inlined.
- **Confidence / level:** flag-as-measure ("may now escape and allocate; verify with an allocation
  profiler"). P3.
- **Fix:** keep the object local; remove the escaping store or capture.

## J1 Escaping allocation defeats escape analysis

- **Flag:** a per-span or per-tag object that is stored in the tag map, the span or a collection,
  iterated at serialization, or passed to a megamorphic call. It escapes, so the JIT cannot
  scalar-replace it.
- **Not when:** the object is transient: created, used and dropped inside code that inlines. Those
  objects are eligible for escape analysis and usually cost nothing.
- **Confidence / level:** flag-as-measure. P3, raised for the per-span core.
- **Fix:** store the data densely (positional fields or arrays) instead of in per-item wrapper
  objects.
- **Why:** "the JIT will scalar-replace it" is false for escaping objects. To check, use JFR: an
  object that escape analysis removed never shows up in an allocation profile, so if it appears,
  it escapes.
- **Example:** removing escaping per-tag wrapper objects from the tag store cut allocation by about
  half. An earlier change to similar entries that stayed transient measured about zero.

## J16 "Optimizing" a short-lived object defeats escape analysis

- **Flag:** a change that looks like a win but makes escape analysis keep a short-lived object the
  caller drops within the loop or call (iterators, cursors, small result holders, lambdas):
  - *special-casing a path:* returning a shared sentinel (an empty iterator, a cached empty cursor
    or result) on some paths and a fresh object on others. To C2 the result is a merge of "new"
    and "existing", and it won't scalar-replace a merged allocation, so the fresh object becomes a
    real allocation on the common path too. A second `new` of the same class in another branch is
    still a merge of two allocation sites;
  - *inheriting shared bytecode for a hot traversal:* an immutable collection iterated on a hot
    path that inherits `AbstractList`'s or `AbstractCollection`'s iterator, `isEmpty()` or
    `Iterable.forEach`. That bytecode, and its profile, is shared by every subclass in the
    application, so its `size()`/`get()` calls go megamorphic, aren't inlined, and the iterator
    escapes. Mixing list classes at one call site (`emptyList`/`singletonList`/`ArrayList`) does
    the same to the caller's own sites, even unpolluted.
- **Not when:** the object is long-lived, or escapes anyway (stored, returned up the stack, kept);
  sharing it is still a win.
- **Confidence / level:** flag-as-measure ("may keep an object escape analysis would remove;
  verify with `-prof gc`, and with the shared profile polluted first by walking several other list
  classes before the trial, as `BenchmarkUtils.warmUpHashDispatch` does for hashing"). P3.
- **Fix:** construct the object at one site that every path reaches, the empty case included,
  deciding its state before that single `new`, and keep any shared object out of the short-lived
  role. For an inherited traversal, give the class its own iterator, `forEach` and `isEmpty`, so
  their calls see one class.
- **Why:** a quiet benchmark JVM hides it. Measured with the profile polluted first, an inherited
  iterator cost 160 B and about 5× per walk, and `PrintInlining` showed the calls as virtual.
- **Evidence:** `EscapeShapeBenchmark` (internal-api JMH, `datadog.trace.util.escape`) measures
  these shapes across JDKs, in bytes per op on JDK 8 / 17 / 25: `singleSite` and
  `flagOnOneAllocation` 0 / 0 / 0, `mergeWithStatic` (the shared sentinel) 8 / 8 / 8,
  `mergeOfTwoAllocations` 16 / 16 / 16, `backingMegamorphic` (three implementations behind one
  site) 24, and `mergeWithNull` (`return ok ? new X() : null`) 8 / 8 / 0, which is still a trap
  on the Java 8 the tracer supports. `Maybe` is the worked example: one construction site, the
  outcome in a plain nullable field rather than a singleton, and `@NoEscape`;
  `MaybeUsagePatternsBenchmark#badMultiConstructionSite` shows two construction sites costing
  16 B/op.

## J4 GC pressure raises tail latency

- **Flag:** new hot-path allocation, as a second consequence of #1: more allocation means more GC
  pauses, which raise the application's tail latency, not just its throughput.
- **Not when:** the allocation is rare or cold.
- **Confidence / level:** flag-as-measure ("may raise tail latency; verify under load with a
  realistic heap"). Same level as the #1 finding it adds to.
- **Why:** assume G1 or Parallel GC. ZGC has short pauses but is not common.
