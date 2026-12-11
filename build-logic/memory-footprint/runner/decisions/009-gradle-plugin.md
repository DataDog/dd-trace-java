# 009. Build and run footprint capture with Gradle

Status: accepted.

Use the included build to publish capture and fixture plugins. The capture plugin consumes the
agent archive, runner and fixture JARs through Gradle configurations and file providers. Gradle
compiles the runner, resolves its pinned dependencies, and selects a JDK 17 toolchain. The runner
launches the measured JVMs and freezes their artifacts in the run directory. The frozen probe
can resume an interrupted capture with the same JDK and artifacts.

| Design | Benefit | Cost |
| --- | --- | --- |
| Gradle plugin and a Java tooling project | Gradle knows which tasks produce the agent, fixtures and runner. Diagnostics, capture, resume and assembly use the same build entry point. | The tooling project owns a runtime classpath and an isolated heap analysis variant. |
| Task calling a source-file launcher | The runner can be edited and invoked with little build setup. | The launcher resolves a second dependency graph outside Gradle. Task input wiring cannot describe its resolved Java classpath. |
| Measure in existing agent and integration test tasks | Reuses library setup and operation assertions. | Test tracers and runners affect the heap and do not provide the matched process baseline used by the calculator. |

Discover fixture variants from the instrumentation aggregate's runtime dependency graph. Each
instrumentation project opts in by applying the fixture plugin, which publishes application code
independently of its production artifacts. The reference profile schedules specific HTTP, executor
and messaging operations and verifies their lifetime at each checkpoint. A new measured operation
needs a fixture, scheduling and checkpoint evidence. The inventory still reads the packaged agent,
so instrumentation can appear in the catalogue before a cost is measured.

Fixtures declare their control IDs in `memoryFootprintFixture`. A single fixture can exercise
several controls, as Spring MVC does with Servlet. The plugin derives dependency aliases and
embeds the metadata in the fixture JAR. Catalogue assembly reads that metadata from the frozen
JAR, so it uses the metadata that accompanied the measurements.

## Reuse application code from tests

Share client setup, server setup or application operations between an instrumentation test and a
capture fixture when both need the same behaviour. Put the shared code in a fixture JAR that the
runner and the test can use. The instrumentation test keeps its assertions and test tracer.
The capture runner runs the operation with and without the packaged agent in separate JVMs.
It controls the number of operations in flight, measures again after they drain, and holds a trace
export at the local intake to measure the writer.

The Java instrumentation test harness installs `CoreTracer` with a `ListWriter` that stores traces
for assertions. The footprint runner measures the packaged agent's writer and buffers. For Kafka,
the fixture also keeps producer callbacks queued until the probe has sampled them. These lifecycle
requirements determine which parts of an existing test can be shared.

JOL layout tests can explain a change found in a capture. For example,
`ScopeAndContinuationLayoutTest` checks the shallow sizes of a scope and a continuation.
The catalogue gets its totals from the joint capture, which counts an object reachable from
several roots once.

## Resume and publication

Capture is an on-demand, machine-dependent task. Persist progress by repetition and use the
run manifest to validate resumed inputs. Assemble the catalogue from a completed reference.
Changing capture inputs requires a new run directory. Existing runs can be imported or resumed
with their frozen runner.

Gradle's locked runtime graph also aligns six transitive artifacts across Commons IO, Jackson,
and SLF4J. Earlier runs retain the exact binaries recorded in their manifests.

The plugin resolves runner and heap analysis variants from its companion project
`:memory-footprint-runner` in `build-logic`. The agent project supplies its archive and fixture
graph and owns the assembly and delivery tasks. This ties the catalogue to the archive it
measures and keeps both Java tool classpaths separate from Gradle's. The default run
directories live under `memory-footprint/runs` in the agent build directory. An explicit run
directory outside `build/` keeps captures across `clean`.

Serve and ZIP the same prepared site directory, containing the calculator assets bundled in the
plugin and the assembled catalogue. HTTP pages load the adjacent catalogue automatically. The file picker
supports direct file access and serves as a fallback if the HTTP catalogue is unavailable.
