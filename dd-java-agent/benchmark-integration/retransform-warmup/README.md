# Re-warmup cost of late retransformation

Retransforming a class that is already loaded and hot is not free, even when the new bytes are
identical: the JVM discards the compiled code of the class and of everything that inlined it, and
the application warms up again under live traffic. Instrumentation targets the classes that every
request flows through (servlet entry points, HTTP clients, executors), so late transformation hits
the classes where this cost is highest.

This benchmark measures that cost on Spring PetClinic under steady load, with a trigger at 60 s of
JVM uptime, well after warmup:

| Arm | What happens at 60 s |
|---|---|
| `baseline` | nothing; the tracer instruments from the start |
| `deferred` | `dd.experimental.defer.integrations.until=60s`: the tracer retransforms the classes it deferred |
| `control` | the tracer from the start, plus `src/retx/RetransformAgent.java` retransforming about 1,500 loaded Spring, Tomcat and Thymeleaf classes with **identical bytes**, in one call |
| `control-each` | the same, one `retransformClasses` call per class |

## Running

```shell
./gradlew :dd-java-agent:shadowJar
DD_AGENT=$PWD/dd-java-agent/build/libs/dd-java-agent-<version>.jar \
  dd-java-agent/benchmark-integration/retransform-warmup/run.sh control
```

Each arm takes about 3 minutes. `run.sh` fetches PetClinic at a pinned commit through
`../fetch-petclinic.sh`, sends traces to the local Agent stub, records JFR, and prints a summary:

```
control: before 12.3k req/s, worst 4.3k req/s at 61 s (-65%, p99 7.70 ms, max 66.42 ms), recovered to 95% of steady state (12.3k) at 66 s, lost work 2.1 s at full speed
```

Lost work is the throughput missing against the steady state until recovery (the first of five
seconds back at 95% of it), expressed as seconds at full speed. The steady state is the level before
the trigger, except for `deferred`, which runs uninstrumented before the trigger: there it is the
level over the last 30 s.

`build/out/<arm>-timeline.csv` has one row per second of JVM uptime: requests, p50, p99 and max
latency, deoptimizations, compilations, and compile time.

### Restricting CPUs (Linux)

`APP_CPUS` pins PetClinic to the given CPUs with `taskset -c` and sets `-XX:ActiveProcessorCount`
to match, so the JVM sizes its compiler and GC threads for them, as in a container with a CPU
limit. `LOAD_CPUS` pins the load generator and Agent stub to other CPUs, so they don't compete with
the application:

```shell
APP_CPUS=0 LOAD_CPUS=1-4 TAG=-1cpu DD_AGENT=... run.sh control
```

With few CPUs, recompilation after a retransformation competes directly with request threads.

## Results

PetClinic with the tracer, JDK 17 (Zulu), 8-core laptop, one run per arm (2026-12-01):

| Arm | Before | Worst second | p99 / max at worst | Recovery | Lost work |
|---|---:|---:|---|---|---:|
| `control` (1,538 classes, one call, 619 ms) | 13.3k req/s | 3.2k (−76%) | 10.6 / 67 ms (from 1.5 / 3 ms) | ~14 s | 6.0 s |
| `deferred` | 15.0k req/s | 4.8k (−68%) | 5.7 / 85 ms | ~33 s to 95% | 6.7 s |
| `control-each` | 13.2k req/s | 150–600 (−97%) for 58 s | p50 35–65 ms | ~5 s after the last call | 59.3 s |
| `baseline` | 8–13k req/s | no drop | – | – | – |

- In `control` no code changes, yet the JVM runs about 2,600 compilations and ~12 s of compiler
  time in the next 10 s, competing with request threads.
- One call per class keeps the application in re-warmup for the whole sequence, because each
  redefinition deoptimizes its dependents separately.
- `deferred` runs uninstrumented before the trigger, so part of its drop is tracing switching on;
  its steady state afterwards is lower for the same reason.

These numbers were taken before this benchmark used the pinned, extracted PetClinic jar and the
Agent stub, so absolute throughput differs; the shape of the drop is the point. Single runs vary
a lot: a later `control` run through this script, on a busier machine, dropped 65% and lost 2.1 s.
Compare arms over several runs before drawing conclusions from the size of the effect.

## Caveats

- The load generator waits for each response before sending the next request, so it under-reports
  latency during a stall (coordinated omission). Read the throughput drop first.
- One run per arm on a laptop. A single-CPU run (Linux `taskset`), where compiler threads compete
  directly with request threads, is not covered yet.
