# Benchmarks

GitLab CI configuration for the benchmarks that run on the
[Benchmarking Platform](https://datadoghq.atlassian.net/wiki/spaces/APMINT/pages/2419261562/Benchmarking+Platform),
plus the macrobenchmarks from the Speedlab project.

## Layout

- `benchmarks.yml`: dsm-kafka and debugger benchmarks.
    - `dsm-kafka-producer-benchmark` and `dsm-kafka-consumer-benchmark` extend
      `.dsm-kafka-benchmarks`.
        - Run JMH microbenchmarks via `bp-runner`, then convert, upload and comment on the PR.
        - Steps live in the `java/kafka-dsm-overhead` branch of
          [benchmarking-platform](https://github.com/DataDog/benchmarking-platform).
    - `debugger-benchmarks`: k6 load test against Spring petclinic.
        - Runs via `bp-runner`, then converts, uploads and comments on the PR.
        - Steps live in the `java/debugger-benchmarks` branch of
          [benchmarking-platform](https://github.com/DataDog/benchmarking-platform).
- `java-benchmark-configs.yml`: `needs` and `rules` overrides for the spring-petclinic,
  insecure-bank, startup and dacapo parallel jobs included from
  [apm-sdks-benchmarks](https://github.com/DataDog/apm-sdks-benchmarks/tree/main/.gitlab).
    - Change the jobs themselves there.

## Macrobenchmarks: Speedlab

The top-level `.gitlab-ci.yml` includes the Speedlab macrobenchmark jobs from
[`DataDog/apm-reliability/speedlab`](https://gitlab.ddbuild.io/DataDog/apm-reliability/speedlab)
in the `benchmarks` stage, next to the apm-sdks-benchmarks parallel jobs. They measure this
pipeline's build: each benchmark job runs on its own EC2 host with the agent jar that
`publish-artifacts-to-s3` uploads for this pipeline, against the latest `master` build as
baseline, and its convert job turns the results into Benchmarking Platform format.

| Include | Workload |
| --- | --- |
| `ci-sdk-java-startup-petclinic.yml` | Startup of spring-petclinic, with the product conditions |
| `ci-sdk-java-startup-insecure-bank.yml` | Startup of insecure-bank, with the product conditions |
| `ci-sdk-java-load-petclinic.yml` | Load on spring-petclinic, with the product conditions |
| `ci-sdk-java-load-petclinic-sca.yml` | Load on spring-petclinic, with the SCA conditions |
| `ci-sdk-java-load-insecure-bank.yml` | Load on insecure-bank, with the product conditions |
| `ci-sdk-spring-petclinic-tracing.yml` | Load on spring-petclinic, with tracing |
| `ci-sdk-java-dacapo-tomcat-tracing.yml`, `ci-sdk-java-dacapo-biojava-tracing.yml` | DaCapo tomcat and biojava, with tracing and profiling |
| `ci-sdk-java-dacapo-tomcat-appsec.yml`, `ci-sdk-java-dacapo-biojava-appsec.yml` | DaCapo tomcat and biojava, with AppSec and IAST |
| `ci-sdk-java-kafka-producer.yml`, `ci-sdk-java-kafka-consumer.yml` | Kafka producer and consumer JMH benchmarks, with Data Streams Monitoring off and on |

The jobs are allowed to fail. Setting `SPEEDLAB_RUN=true` on a pipeline starts
them; `SPEEDLAB_RUN_JOBS`, a job-name regex, limits that to matching jobs and
leaves the others manual. The `workflow:rules` in `.gitlab-ci.yml` set these
variables per pipeline:

| Pipeline | Benchmark jobs started |
| --- | --- |
| `master`, daily cache schedule (`POPULATE_CACHE`, 02:00 UTC) | all |
| `release/v*` branches | all |
| `master`, any other pipeline (e.g. push) | `speedlab-java-startup-petclinic`, `speedlab-java-startup-insecure-bank`, `speedlab-java-dacapo-tomcat-tracing` and `speedlab-java-dacapo-biojava-tracing` |
| PRs and other branches, tags | none (manual) |

Convert and check jobs run after their benchmark job succeeds.

To start them on another pipeline, run it with the pipeline variable
`SPEEDLAB_RUN=true`, optionally with `SPEEDLAB_RUN_JOBS=/regex/` to start only
the matching jobs. Pipeline variables take precedence over the `workflow:rules`
ones; on `master`, such a pipeline still gets the `SPEEDLAB_RUN_JOBS` subset above
unless it also sets `SPEEDLAB_RUN_JOBS=/.*/`.

`speedlab-check-*` jobs compare the startup, `java-load-petclinic` and
`java-load-petclinic-sca` results with thresholds committed in Speedlab.
Suites, conditions and thresholds are maintained in Speedlab; see its
`docs/sdk-ci.md` and `docs/grid.md`.

## Marking a benchmark as flaky

Add it to `FLAKY_BENCHMARKS_REGEX` in the suite's file:

- dsm-kafka: `.dsm-kafka-benchmarks` in `benchmarks.yml`.
- debugger: `debugger-benchmarks` in `benchmarks.yml`.

The benchmark still runs and reports, but doesn't fail performance quality gates, such as the
SLO-based `*-check-slo-breaches` jobs of the apm-sdks-benchmarks suites.

- The regex matches anywhere in the scenario name.
    - `KafkaConsumerBenchmark` quarantines every `KafkaConsumerBenchmark` method across
      configurations.
    - Anchor with `^...$` to target one scenario.

```yaml
FLAKY_BENCHMARKS_REGEX: "^only-tracing-dsm-disabled-benchmarks/KafkaConsumerBenchmark\\.benchConsume$"
```

Open a ticket to fix or remove it. See
[Flaky Benchmarks Monitoring](https://datadoghq.atlassian.net/wiki/spaces/APMINT/pages/7223313012/Flaky+Benchmarks+Monitoring).
