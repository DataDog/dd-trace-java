# 002. Add contributions within a lifecycle phase

Status: accepted for the pilot.

Fit fixed terms for heap and metaspace and a live-request term for heap, with signed pairwise
interactions. Record the
post-startup checkpoint, warmed idle state, held requests, matching drained state and blocked
export. Estimate the live-request term from the slope between two held-minus-drained pairs.
Withhold the full feature combination and reserve other live-request counts for validation.

| Option | Benefits | Costs |
| --- | --- | --- |
| Phase model with interactions | Accounts for reused infrastructure, separates persistent growth from active request state, and exposes the size of each adjustment. | Assumes pairwise interactions and a linear live-request term within a narrow workload. Capture cost grows with feature count. |
| Sum isolated feature sizes | Simple to capture and explain. | Shared dependencies and conditional instrumentation can change costs when features are combined. |
| Look up exact captured combinations | Preserves observed nonlinearities and is easy to validate against repetitions. | No interpolation or estimate for an omitted combination. An exhaustive matrix grows exponentially. |

Measure a bounded identity-deduplicated heap graph with JOL shallow sizes, including sampled
injected fields. Keep post-GC process heap residuals visible. Report metaspace used and committed
independently. The startup checkpoint and blocked export describe separate states, and a wire
payload size describes export evidence. Additional queue sizes, true startup peaks and independent
span or message coefficients require separately controlled workloads. Profiling and CI Visibility
are disabled throughout.

## First matrix and follow-up

The first standalone matrix overpredicted active heap by up to 32.45% at 16 requests. The
one-request checkpoint counted byte arrays from the writer and the debugger source-file tracking
queue. At the full-selection startup checkpoint, source-file tracking alone held about 6.77 MiB
of large class-file arrays. That tracker was enabled independently of Dynamic Instrumentation.

Disable source-file tracking for the scoped profile. Control the trace export boundary through
explicit flushes, with small batches to release chunks retained from the preceding large batch.
The second matrix passed the phase-total target. Its one-request delta still included several
KiB of background variation, enough to swamp the live span and scope footprint in some selections.
Fit the slope between 4 and 16 requests, using paired differences at both counts. Capture 1, 8,
and 24 requests for validation and expose the observed active-to-drained changes in the calculator.
The earlier matrices and the diagnostic captures remain in the local run directory.
