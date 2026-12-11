# 004. Store measured workload profiles in one catalogue

Status: superseded for the main calculator by [ADR 007](007-instrumentation-catalogue.md).

Use one file with per-workload models and validation. Each standalone workload controls one traffic unit and
has a matched no-agent baseline. Servlet, Spring MVC and Java executors can be combined in the
Spring profile because they run in the same fixture. Kafka, SQS and S3 use independent fixtures.
The [joint profile](006-independent-joint-traffic.md) extends the catalogue with two traffic axes.

| Option | Benefits | Costs |
| --- | --- | --- |
| One catalogue with workload profiles | One file to load. Each estimate uses a matched baseline and includes shared core tracing once. | Combinations that cross profiles require a joint capture. |
| Combine independent calibration terms | One universal configuration screen. | Common tracer services, classloading and overlapping callbacks would need explicit joint calibration to avoid duplicate charges. |
| One combined fixture for every integration | Direct evidence for mixed configurations. | Feature interactions and independently variable traffic require more controlled experiments. |

Use Spring MVC with a held executor task, a real Kafka producer with a local KRaft broker and a
queued callback, and AWS SDK v2 with loopback SQS and S3 responses. Pin the fixture binaries.
Check module applicability after warmup and the number of captured live Kafka callbacks or AWS
spans during each held batch. Profiles with three switches reserve the joint selection for
validation. Single-integration profiles reserve the last repetition and uncalibrated counts.

Gradle's on-demand `captureMemoryFootprint` task supplies the assembled agent jar via its output
provider. [ADR 009](009-gradle-plugin.md) describes the current Gradle entry points.
