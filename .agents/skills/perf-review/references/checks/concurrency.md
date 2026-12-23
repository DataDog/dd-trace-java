# Concurrency — J17

Base P3.

**J17 — Lock guarding publishable state → compare-and-set on an immutable snapshot** *(policy from
2026-10-22, APMLP-2100)*. **Prefer a CAS over `synchronized` / `Lock` whenever possible.**

**Flag:**
- a **new or added** `synchronized` block or `ReentrantLock` whose critical section only reads the
  current state, computes the next state and writes it back (one field, or several that could form
  one immutable snapshot);
- any **per-instance lock object** (`private final Object lock = new Object()`) on a per-span or
  per-trace type.

**Mechanism.** From JDK 15 (biased locking off by default, removed in 18) a monitor enter is itself
a CAS on the object header, so the lock costs the atomic **plus** monitor bookkeeping, often plus a
lock object allocated per instance. `synchronized` also pins virtual-thread carriers on JDK 21–23,
and under contention a lock parks threads where a CAS retries. Measured on `PTags`' per-trace
sampling lock (2026-10-22): −24 B per `PTags` on every JDK and +7–28% throughput in span-level
benchmarks on JDK 17/21.

**Accepted cost.** The only loss was JDK 8/11 with default flags, where biased locking makes an
uncontended `synchronized` nearly free. That cost is accepted by policy, as those JVMs are a
shrinking minority (about 30% of orgs), so a lock → CAS swap is not a measure-nudge (see
`posture.md`). For code that must stay optimal on JDK 8/11, the adaptive immutable-state updater
(APMLP-2099, **coming**) will choose `synchronized(owner)` there.

**Fix.** An immutable snapshot behind one volatile field, updated by a CAS loop through an
`AtomicReferenceFieldUpdater`: compute the next state from the one read, return it unchanged for a
no-op (and skip the CAS), retry on failure.

**Correctness is the review, not a measure-nudge.** Check:
- (a) any state the lock also covered outside the snapshot must move into it, or be ordered so that
  a racing writer's CAS fails and it retries (e.g. clear a flag *before* the competing CAS) —
  stress tests rarely hit a wrong order, so reason about it;
- (b) the compute step runs again on every retry, so it must not have non-idempotent side effects
  (clearing identity-keyed caches is fine);
- (c) ABA is safe when every successful CAS installs a freshly allocated snapshot;
- (d) a concurrency test should race two operations whose outcome is the same in either order, so
  a lost update fails it.

**Don't flag** where a lock is still right:
- an invariant that can't reasonably be one immutable snapshot;
- state whose per-update copy costs more than the lock (large or mutable collections);
- a critical section with blocking or non-repeatable work.

**Confidence / severity.** flag-with-confidence — P2 on a per-span or per-trace type, P3
elsewhere. Not flag-as-measure: the policy already settles the performance question.
