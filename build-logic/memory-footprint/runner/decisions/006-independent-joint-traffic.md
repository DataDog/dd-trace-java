# 006. Measure request and message axes in one agent JVM

Status: accepted.

Run all four integrations in the same fixture and capture a matched no-agent baseline. A Spring
MVC route submits one executor task per request. A separate local driver starts Kafka and SQS
publishes without running that route. The message count covers equal numbers of Kafka and SQS
publishes, regardless of which tracing switches are selected. The Spring switch includes Servlet
tracing for the inbound request.

| Design | Benefit | Cost |
| --- | --- | --- |
| Independent request and balanced message axes | Models the requested mixed workload with one shared tracer baseline. | Covers one Kafka/SQS mix. |
| Independent Kafka and SQS axes as well | Supports uneven producer loads. | Adds a third dimension and requires mixed-load calibration for another variable. |
| Send one message from every Spring request | Reuses the application route for every operation. | Fixes the ratio between requests and messages. |

Fit each traffic term from paired active and drained captures at two loads while the other axis
is at zero. Use the warmed idle footprint for fixed active costs. An initial pairwise fit on the
51 captures underpredicted the full-selection idle heap by 15.84% and startup metaspace used by
46.64%. Use the full measured feature matrix and express the difference from each lower-order
combination as a signed adjustment. Fit the first two JVM repetitions and validate against the
last repetition. Validate asymmetric mixed points and a mixed point at the upper end of both
axes independently of the single-axis fit. Preserve observed traffic deltas separately from
total phase errors.

The full fit passed the heap target at every validation point. All metaspace misses came from
the executor-only holdout, where fewer classes loaded in the held-out JVM. Three additional
executor-only captures matched the original fit repetitions. The catalogue retains the original
holdout and gives the calculator a validation status for each metric.
