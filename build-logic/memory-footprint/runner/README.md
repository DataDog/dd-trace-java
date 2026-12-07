# Java agent memory footprint calculator

Capture the packaged Java agent on demand and open the resulting catalogue in a local browser.
The joint fixture runs Servlet, Spring MVC, Java executors, JDBC, Kafka, SQS and S3 together.
CI Visibility and Profiling are disabled in every measured JVM.

## Run

From the repository root, run the calculator with Gradle. Capture uses a HotSpot JDK 17.

```sh
./gradlew :dd-java-agent:serveMemoryFootprint
```

Open `http://127.0.0.1:8080/`. The page loads the adjacent `catalogue.json` automatically.
Set `-PmemoryFootprintPort=<port>` to change the port. The server uses the Gradle daemon's
JDK, which must be 18 or later. Cancel the build to stop it.

| Task in `:dd-java-agent` | Output |
| --- | --- |
| `assembleMemoryFootprintCatalogue` | `build/reports/memory-footprint/catalogue.json` |
| `prepareMemoryFootprintSite` | `build/reports/memory-footprint/site/` with the page and catalogue |
| `archiveMemoryFootprintSite` | `build/reports/memory-footprint/memory-footprint-site.zip` |

Serve the extracted ZIP with any static HTTP server, or open its `index.html` directly and use
the file picker to select the extracted catalogue. Both delivery tasks use the calculator assets
bundled with the plugin.
The assembled catalogue includes the model and validation observations. The raw captures stay
in the run directory.

The `dd-trace-java.memory-footprint` plugin uses `:dd-java-agent:shadowJar` and resolves the capture
runner and heap analyser separately from its companion project in `build-logic`. It selects the
fixture JARs from the instrumentation aggregate's runtime dependency graph. The reference capture
runs the fixtures jointly. The assembly task combines the reference with the assembled agent's
inventory.
Each request also runs a JDBC query and an S3 PutObject. The capture measures a no-agent control
and selected integration combinations in three fresh JVMs per configuration. It holds
4, 16, 32 and 64 operations on each axis separately, plus three mixed points.

Agent infrastructure is fixed. Integrations enabled by default start checked, and opt-in
integrations start unchecked. A stock default describes the agent setting. Application classes
determine which integrations apply. Search the inventory by name, ID, or available dependency
metadata. The estimate marks enabled entries whose costs are missing from the subtotal.

Request and message counts are independent and both accept zero. Messages count individual
publishes and use an even total for the 50/50 Kafka/SQS split. The throughput calculator
multiplies the rate by mean time in flight and can apply the rounded result to either axis.
Counts above 64 use an explicitly labelled extrapolation. The limit comes from the capture's
configured fixture and sample points. Its per-operation costs describe this Tomcat workload.
Netty-based or structured-concurrency workloads need their own measurements.

Toggle Spring MVC and Servlet independently. The Servlet measurement groups the Servlet,
service and filter settings used in this fixture. The AWS SDK/SQS measurement includes
shared SDK tracing, which also applies to the S3 request when enabled. The S3 setting adds its
specific interceptor. The joint model counts one core term and one AWS SDK/SQS term.

To serve or archive an existing reference, pass its directory to either task:

```sh
./gradlew :dd-java-agent:archiveMemoryFootprintSite \
  -PmemoryFootprintReferenceRun=dd-java-agent/build/memory-footprint/runs/gradle-joint
```

The reference must match the packaged agent by hash and its recorded JDK must be available.

## Fixture modules

Each fixture module applies `dd-trace-java.memory-footprint-fixture`, puts application code in
`src/memoryFootprint/java`, and declares its agent control IDs in `memoryFootprintFixture`.
The plugin derives search aliases from direct external dependencies on the fixture's compile
classpath and writes the metadata into the fixture JAR. The agent plugin selects the fixture
variants separately from the instrumentation JARs used in packaging. To measure a new operation,
add it to the reference fixture and verify its activation and lifetime at the capture checkpoints.
Test helpers for client setup and application operations can be shared when they support those
checkpoints. See
[reusing application code from tests](decisions/009-gradle-plugin.md#reuse-application-code-from-tests).

## Resume

Rerun `assembleMemoryFootprintCatalogue` after an interruption with the same inputs. The default
reference run is stored in `dd-java-agent/build/memory-footprint/runs/reference`. Use
`-PmemoryFootprintRunDirectory=<directory>` to start a capture with changed inputs or keep it
outside the build directory. `clean` removes runs under `build/`.

The run directory contains `run.json`, frozen agent and probe jars, copied dependency jars,
and the completed repetition files. The manifest records JDK and artifact hashes and embedded
agent build identity. A repetition becomes reusable when its JSON file is atomically published.

```sh
./gradlew :dd-java-agent:resumeMemoryFootprintReference
```

Resume verifies the artifacts, uses the frozen runner, and starts from the first unfinished
repetition. The capture lock prevents concurrent writers. The Gradle reference is published
after its frozen inputs are ready. If a standalone diagnostic is interrupted before `run.json`
is published, start a run with another output directory. Logs and snapshots from completed
repetitions remain available.

Rebuild a completed catalogue without launching any JVM workloads:

```sh
./gradlew :dd-java-agent:compileMemoryFootprintReference
```

For a quick verification, copy the reference configuration, set `repetitions` to 1, `selections`
to `[-1, 0, 127]`, and `concurrentRequests` to `[4, 16, 64]`. Run
`captureMemoryFootprintReference` with `-PmemoryFootprintReferenceConfig=<file>` and a separate
`-PmemoryFootprintRunDirectory=<directory>`. The compact run exercises startup, traffic, drain
and export, and emits an incomplete reference catalogue.

## What the capture measures

The development probe runs after the packaged agent in an isolated JVM. It checks effective
product configuration and reads integration applicability after warmup. Each fixture keeps its
operation in flight until the checkpoint. The probe follows agent-owned values from sampled Servlet
and JDBC fields, Kafka's queued callbacks and the AWS SDK execution attributes. Kafka uses a
loopback KRaft broker in a separate JVM. SQS and S3 use loopback responses and synthetic credentials.

The runner disables timed writer flushes for this fixture. It explicitly flushes the tracer
before idle and drained checkpoints, then sends and flushes five single-request batches to let
the writer release excess chunks from the previous batch. For blocked export, the runner flushes
the configured batch while the local intake holds its response. Debugger source-file tracking
is disabled independently of Dynamic Instrumentation.

| Phase | Snapshot |
| --- | --- |
| Post-startup | The server is ready, before the first workload request. |
| Warmed idle | Requests and maximum concurrency have warmed and drained. |
| In-flight traffic | A known number of requests, executor tasks or messages are held. A matched drained checkpoint measures what survives completion. |
| Blocked export | The local intake holds the response to a trace export. The capture records the wire payload size and accounts for heap reachable at the checkpoint. |

The probe uses launch-time instrumentation with [JOL](https://openjdk.org/projects/code-tools/jol/)
to size a bounded, identity-deduplicated graph from initialised agent statics, agent thread locals
and sampled application objects. Class mirrors, threads and classloaders are shallow boundaries.
The probe adds roots for existing agent-class reflection caches and fields of the agent's
classloader. It includes the archive data behind the exact agent JAR. Other weak referents and
application graphs beyond sampled objects are excluded. Objects reached by several roots contribute
once. The capture records object counts, unreadable fields, graph boundaries and the post-GC
process-heap delta for comparison.

`jcmd VM.metaspace scale=1` measures metaspace used and committed. Both include class space.
They describe the same storage at different levels. The four phases and three metrics are separate
views. Whole heap attribution, native memory outside metaspace, RSS, true startup peaks, varying
the Kafka/SQS mix, and arbitrary export queue occupancy are outside the measured scope.

## Catalogue contract

`schemaVersion: 4` contains the shipped instrumentation inventory and a shared reference.
The reference maps measured feature bundles to agent switches. Add each fixed term once and
multiply each traffic term by the number in flight. A negative interaction subtracts the excess
of the individual estimates over the joint measurement. A positive interaction adds the
difference when the joint measurement is larger. [Design and examples](decisions/008-expanded-joint-capture.md)

The joint model fits traffic from paired active and drained measurements at 4 and 16 operations.
The fixed active terms come from warmed idle. The capture fits the first two JVM repetitions and
checks the final repetition, held-out feature combinations, and loads outside the calibration
points. The catalogue exposes the measured combinations and reports the 10% phase-total target
for each metric. Estimates for other combinations use the fitted terms and carry a coverage
label. The active heap comparison also shows the change from drained to active.

## Verification

```sh
./gradlew :build-logic:memory-footprint-runner:test
FOOTPRINT_CATALOGUE=dd-java-agent/build/reports/memory-footprint/catalogue.json \
  node --test build-logic/memory-footprint/src/test/js/model.test.js
```

The implementation choices and alternatives are in the [ADRs](decisions).

## Expanded capture results

The Gradle-built runner completed 135 JVM captures on Corretto 17.0.21+11-LTS on arm64.
Bounded heap met the 10% held-out error target. Both metaspace metrics exceeded it.

In the earlier `runs/joint` reference, the worst held-out bounded heap error was 5.24%.
With all seven measured switches enabled, 64 requests and 64 messages yield a 9.97 MiB active
estimate, including one 6.94 MiB core term. The observed median was 10.30 MiB, a 3.23% difference.

Metaspace committed and used missed the 10% target, reaching 14.32% and 14.62% respectively.
The misses occurred in the all-except-S3 and all-except-Servlet selections. Their held-out
JVMs loaded roughly 565 fewer classes at startup and used about 2 MiB less metaspace than
the fit repetitions.

## Idle heap ownership

The original Servlet and JDBC capture reported 4.75 MiB of unassigned idle heap. To investigate,
capture matched dumps with [the idle configuration](profiles/idle-ownership.json), then analyse them:

```sh
./gradlew :dd-java-agent:captureMemoryFootprint :dd-java-agent:analyseMemoryFootprintIdleHeap
```

`-PmemoryFootprintConfig=<file>` selects a diagnostic profile. Capture and analysis default to
`dd-java-agent/build/memory-footprint/runs/idle-diagnostic`. If the profile sets `outputDirectory`,
pass that location to the analyser with `-PmemoryFootprintIdleRun=<directory>`.

The original probe increased the matched idle heap delta by 1.83 MiB in three controlled pairs.
Almost all of it was JDK reflective metadata created by traversal. The revised probe reduced
the measured overhead to 0.26 MiB. The added agent metadata roots account for about 299 KiB of
objects that no prior root reaches. The revised JOL and post-GC comparison leaves 2.34 MiB
unassigned. The independently marked dump partition leaves 2.23 MiB outside the graph.

| Largest categories outside the graph in the revised dumps | Median delta |
| --- | ---: |
| Arrays and strings without a unique named owner | 792 KiB |
| JDK reflection | 554 KiB |
| Other agent classes and objects they reference | 279 KiB |
| Agent instrumentation and Byte Buddy | 239 KiB |

The reflection category includes about 262 KiB created by the revised probe. The nearby referrer
categories show candidate ownership. The calculator includes the identity-deduplicated metadata
roots.
