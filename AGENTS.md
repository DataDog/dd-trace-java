# Agent context for dd-trace-java

Datadog Java APM agent (`dd-trace-java`): a Java agent that auto-instruments JVM applications at runtime via bytecode manipulation.
The agent provides tracing, profiling, application security (AppSec and IAST), CI Visibility, Universal Service Monitoring (USM), and LLM Observability.

## Project layout

See [ARCHITECTURE.md](ARCHITECTURE.md) for detailed module descriptions.

```
dd-java-agent/            Main agent (shadow jar, instrumentations, product modules)
dd-trace-api/             Public API & configuration constants
dd-trace-core/            Core tracing engine (spans, propagation, writer)
dd-trace-ot/              Legacy OpenTracing compatibility library
internal-api/             Internal shared API across modules
components/               Shared low-level components (context, environment, json)
products/                 Sub-products (feature flagging, metrics)
communication/            HTTP transport to Datadog Agent
remote-config/            Remote configuration support
telemetry/                Agent telemetry
utils/                    Shared utility modules (config, time, socket, test, etc.)
dd-smoke-tests/           Smoke tests (real apps + agent)
docs/                     Developer documentation (see below)
```

## Key documentation (read on demand, don't load upfront)

| Topic | File |
|---|---|
| Project layout & design | [ARCHITECTURE.md](ARCHITECTURE.md) |
| Building from source | [BUILDING.md](BUILDING.md) |
| Contributing & PR guidelines | [CONTRIBUTING.md](CONTRIBUTING.md) |
| How instrumentations work | [docs/how_instrumentations_work.md](docs/how_instrumentations_work.md) |
| Adding a new instrumentation | [docs/add_new_instrumentation.md](docs/add_new_instrumentation.md) |
| Adding a new configuration | [docs/add_new_configurations.md](docs/add_new_configurations.md) |
| Testing | [docs/how_to_test.md](docs/how_to_test.md) |
| Reproducing timing-sensitive CI flakes | [Reproduction guide](docs/how_to_test.md#reproducing-timing-sensitive-ci-failures) |
| Writing JUnit tests | [docs/how_to_test_with_junit.md](docs/how_to_test_with_junit.md) |
| Writing a smoke test | [docs/how_to_smoke_test.md](docs/how_to_smoke_test.md) |
| Working with Gradle | [docs/how_to_work_with_gradle.md](docs/how_to_work_with_gradle.md) |
| Bootstrap/premain constraints | [docs/bootstrap_design_guidelines.md](docs/bootstrap_design_guidelines.md) |
| Instrumentation/advice constraints | [docs/instrumentation_design_guidelines.md](docs/instrumentation_design_guidelines.md) |
| GitHub Actions workflows | [.github/workflows/README.md](.github/workflows/README.md) |

**When working on a topic above, read the linked file first** — they are the source of truth maintained by humans.

## Build quick reference

```shell
./gradlew clean assemble                  # Build without tests
./gradlew :dd-java-agent:shadowJar        # Build agent jar only (dd-java-agent/build/libs/)
./gradlew :path:to:module:test             # Run tests for a specific module
./gradlew :path:to:module:test -PtestJvm=11  # Test on a specific JVM version
./gradlew spotlessApply                   # Auto-format code (google-java-format)
./gradlew spotlessCheck                   # Verify formatting
```

## Code conventions

- **Formatting**: google-java-format enforced via Spotless. Run `./gradlew spotlessApply` before committing.
- **Static imports**: Prefer static imports for call-style helpers; no wildcard imports. See [the import guidelines](CONTRIBUTING.md#static-imports).
- **Execution context**: Use the Context API for activation, active-span checks, capture, capture flags, and context switching. Use `AgentTracer` for span creation and tracer services. See [Context API usage](docs/how_instrumentations_work.md#context-api) for advice bridges and standalone tracer ownership.
- **Documentation**: Use concise Javadoc comments (`/** ... */`) for class, method, and field documentation.
- **Traversals**: Prefer a `datadog.trace.util.Cursor` (`next()` returns the next element, or null when done) to a hand-written `Iterator`. Add an `Iterator` only when a caller needs one, such as a for-each loop or a JDK API; see `Cursor`'s Javadoc for how to provide both without allocating on a hot path. A `forEach` is still the fastest full walk where nothing needs to be carried out of the loop.
- **Tests**: Write new tests in Java with JUnit 5. Maintain existing Spock tests as needed; new `.groovy` files require an explicit exception. Follow the testing guides above for parameterization, forked tests, and flaky tests.

## PR conventions

- Changing agent guidance? Add or update and run the [matching eval](.llm-validation/README.md#changing-agent-guidance).
- Follow the [contribution guidelines](CONTRIBUTING.md#pull-request-guidelines) and [PR template](.github/pull_request_template.md) for titles, descriptions, size, labels, and draft status.
- Community PRs: see [handle-community-pr](.agents/skills/handle-community-pr/SKILL.md) for reviewing, mirroring, refreshing, and merging external contributor fork PRs.
- Dependency changes: when adding, updating, or removing dependencies, regenerate all affected `gradle.lockfile` files
  and include them in the same PR. See [lockfile updates](docs/how_to_work_with_gradle.md#updating-lock-files).

## Code Review Rules

- **SDK review**: run `/sdk-review` over the committed branch changes before pushing or marking a PR ready. It runs one read-only review per lens (correctness, security, design, performance, maintainability, conventions, cross-SDK consistency) — see [.agents/skills/sdk-review/SKILL.md](.agents/skills/sdk-review/SKILL.md).
- **CI flakiness**: use [reproduce-ci-flakiness](.agents/skills/reproduce-ci-flakiness/SKILL.md) for intermittent timeouts, races, asynchronous test failures, or tests that pass locally but fail in CI.
- **Technical debt**: run `/techdebt` over branch changes before marking a PR ready to catch code duplication, unnecessary complexity, and dead code (refactor-only, never changes behavior) — see [.agents/skills/techdebt/SKILL.md](.agents/skills/techdebt/SKILL.md).
- **Performance**: run `/perf-review` over branch changes before marking a PR ready (advisory, not a merge gate) — see [.agents/skills/perf-review/SKILL.md](.agents/skills/perf-review/SKILL.md).
- **Correctness contracts**: an annotation meta-annotated `@CorrectnessContract` (in `datadog.contract`, e.g. `@Confined`) states a rule code must follow, with a *Checker contract* in its Javadoc. When a change uses a type that carries one, check the change against that contract: a violation is a bug, and there is no suppression.

### Core performance rules

Apply these rules to shipped runtime code in `dd-trace-core/src/main/`, the `src/main/`
tree of every subproject under `internal-api/`, and `components/{collections,function,strings}/src/main/`.
Treat them as advice elsewhere, including tests, benchmarks and build files.

- **Measure performance claims.** Both sides of a before/after use the same JDK, JVM flags, benchmark settings and workload (the same `@Param` values, for example), and name both commit SHAs. Match the rest of the evidence to the claim:
  - *Allocates less*: a JMH `-Pjmh.profilers=gc` before/after. One run of each is enough, since `gc.alloc.rate.norm` is stable when both runs measure the same work.
  - *Faster*: a JMH before/after on the same machine, with enough forks that JMH reports error bars. A gain smaller than the run-to-run variance (an unchanged control drifting more than the claimed gain, say) doesn't support the claim.
  - *Structural* changes that only remove work (an allocation, a lookup, a re-encode) may claim the reduction without numbers, but not a speedup.

  Reviewers should flag a claim that lacks its matching evidence as advisory, not merge-blocking. The author either adds the numbers or narrows the claim to what the evidence shows.

## Critical constraints

- **Bootstrap**: never use `java.util.logging.*`, `java.nio.file.*`, or `javax.management.*` in `premain` code — see [docs/bootstrap_design_guidelines.md](docs/bootstrap_design_guidelines.md).
- **Advice**: never call a static interface method from advice — can cause a `VerifyError` — see [docs/instrumentation_design_guidelines.md](docs/instrumentation_design_guidelines.md).

<!-- Changing this guidance? Add or update and run the matching eval. See .llm-validation/README.md. -->
