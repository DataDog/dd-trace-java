# Kafka macro benchmark

Measures the tracer's per-message cost on Kafka clients by running Kafka's own perf tools
(`kafka-consumer-perf-test`, `kafka-producer-perf-test`) and a small enricher under the agent.

The tools use the standard `kafka-clients` library, so the agent's Kafka instrumentation runs on the
real client paths; no application code is needed.

Three workloads:

| workload | per record | covers |
|---|---|---|
| consumer | fetch and count | extraction, consume span, trace writing |
| producer | send at a fixed rate | produce span, injection |
| enricher | consume, append a few bytes, produce | both sides of propagation on one trace |

The enricher (`Enricher.java`, run as a single source file on Kafka's own jars) is the
stream-processing shape: each record's consume span continues the upstream trace, and its send gets a
child produce span that injects headers for the next service.

## Why this workload

- **The consumer does almost no work per record** (about 0.7 µs to fetch and count), so the tracer's
  cost per record is a large share of the work. That makes it a sensitive, low-noise probe:
  run-to-run spread is about ±2–3%.
- **Every record carries real trace headers:** the topic is filled by an agent-instrumented producer,
  so each consumed record goes through extraction (Datadog, W3C `traceparent` / `tracestate`) and
  gets a consume span. This exercises propagation on every message.
- **Report the absolute cost (µs per record), not the relative throughput drop.** The relative drop
  is large here only because the consumer does so little; the absolute cost carries over to consumers
  that do real work per message.

## Quick start: one command, in containers

`run.sh` runs the consumer (or, with `WORKLOAD=enricher`, a consume-transform-produce enricher)
against a NoAgent baseline on Docker or Podman. There's no broker, Kafka install or prefill to
manage. It works on a laptop and on a Bits worker.

```shell
./run.sh                          # NoAgent vs this checkout (builds the shadow jar)
./run.sh current 1.69.1           # ... and a release
./run.sh base=a.jar head=b.jar    # two jars, named
WORKLOAD=enricher REPS=5 ./run.sh current
```

It prints median records/s and the tracer's cost in µs per record for each variant. These numbers
compare variants on one machine; they are not comparable across machines.

The workload is Speedlab's [`java/kafka-records`](https://github.com/DataDog/speedlab/tree/main/images/java/kafka-records)
leaf, fetched at the revision pinned in `run.sh` (needs read access to DataDog/speedlab).
Each run starts a fresh broker and fills it without an agent. Every record carries the trace headers
dd-java-agent injects, and they are identical in every run. The variant then consumes the records
against an agent stub that serves a real Agent's `/info`. Speedlab runs the same leaf on dedicated
hosts for release-over-release tracking. `SPEEDLAB_LEAF_DIR` runs a local checkout of the leaf
instead, for trying a workload change before it lands in Speedlab. The leaf is fetched through the remote of a
speedlab checkout near this one (`../speedlab`, or `../repos/*speedlab*` as Bits lays them out), if
there is one, then from GitHub over https, then ssh.
On a Bits worker, git reaches GitHub only through a repository proxy that admits the repositories
attached to the session, so **attach DataDog/speedlab to the channel**. Approving network access to
`github.com` doesn't help, because the proxy is a separate check. If the attached checkout is somewhere
else, set `SPEEDLAB_REPO` to its remote (`git -C <that checkout> remote get-url origin`). The shadow jar build takes about
17 minutes there, so pass a prebuilt jar where you have one.

Knobs: `MESSAGES` (3000000), `REPS` (3), `JAVA_HEAP` (256m), `HEADER_PROFILE` (`rule-0.1`, 10% of
traces kept upstream, or `keep-all`), `CONTAINER_ENGINE`. Results go to
`build/results/containerized-<timestamp>/`.

The scripts below run the same kind of measurement directly on the host, with a broker you manage.

## Usage

Requires JDK 17+ (`BENCH_JAVA_HOME`, `JAVA_17_HOME` or `JAVA_HOME`), `curl` and `shasum`.
Set `TRACE_AGENT_PORT` if your local Datadog Agent isn't on 8126.

```shell
./fetch-kafka.sh                      # Apache Kafka 3.9.1, SHA-512 verified, unpacked under build/
./broker.sh start                     # single-node KRaft broker, no agent
./prefill.sh path/to/dd-java-agent.jar        # 10M records with trace headers (once per broker)
./preflight.sh path/to/dd-java-agent.jar      # headers injected? consumer continues the trace?
./preflight-enricher.sh path/to/dd-java-agent.jar   # every output record continues its input's trace?

./run-consumer.sh NoAgent master=path/to/master.jar candidate=path/to/candidate.jar
./run-producer.sh NoAgent master=path/to/master.jar candidate=path/to/candidate.jar
./run-enricher.sh NoAgent master=path/to/master.jar candidate=path/to/candidate.jar

./broker.sh stop
```

Variants are `NoAgent` or `label=path/to/agent.jar`. Each run is a fresh JVM, and the variant order
rotates every rep.

Consumer and enricher runs always read the first `MESSAGES` records of the topic (the enricher finishes the poll
that reaches it, so up to one batch more), so rerunning `prefill.sh` only
appends records that are never read; the headers consumers see come from the agent used for the
first prefill. To change them (e.g. to compare propagation styles), stop the broker, delete
`build/kafka-data/`, and start and prefill again.

A run is rejected, and recorded as an empty CSV row, if the perf tool exits nonzero, if a consumer
or enricher reads fewer than `MESSAGES` records (e.g. the topic is too small), if any enricher send
fails, or if the producer doesn't print its final summary or sends fewer than `RECORDS` records (the
tool logs failed sends without failing). Each enricher run writes to its own output topic
(`bench-enriched-<run>`), deleted after the run; if a delete fails, the sweep stops rather than
measure later runs alongside the leftover topic.

`preflight-enricher.sh` checks all 20 of its records, in order: each output record must carry its
input's trace id and a new span id (the enricher's produce span, not just forwarded headers). Run it
with the `ENRICH_COPY_HEADERS` you'll measure, since that mode changes how the output is produced.

**Environment knobs:**

| variable | default | effect |
|---|---|---|
| `HEAPS` | `256m 128m 64m` (enricher `512m 256m 128m`) | heap sweep; at 64m the enricher is GC-bound even without the agent (likely the producer's 32 MB send buffer) |
| `REPS` | `5` | fresh-JVM runs per variant |
| `MESSAGES` | `10000000` (enricher `3000000`) | records consumed per run |
| `ENRICH_COPY_HEADERS` | `false` | enricher forwards input headers to output records, as Kafka Streams does; the producer then takes the produce span's parent from the forwarded upstream context, as for Streams users. That makes it a sibling of the consume span unless time-in-queue tracing puts a `kafka.deliver` span above the consume span. Also read by `preflight-enricher.sh` |
| `RATE` / `RECORDS` / `HEAP` | `100000` / `3000000` / `256m` | producer: fixed offered rate, run length, heap |
| `DSM` | `false` | Data Streams on/off for all agent variants |
| `AGENT_EXTRA_OPTS` | — | extra JVM/agent options for agent variants |
| `PREFILL_RECORDS` / `RECORD_SIZE` | `10000000` / `100` | topic size and record size |

Results go to `build/results/<consumer|producer|enricher>-<timestamp>/`: a `results.csv`, per-run output, and
GC logs. Each runner ends by printing a summary; `java Analyze.java results.csv [baseline]` reprints
it. Rejected runs are counted per variant and left out of the medians.

For consumer and enricher results, per heap and variant:
- median throughput, with every run shown so bimodality is visible;
- tracer µs per record vs NoAgent;
- change vs a baseline variant;
- young GCs per million records.

For producer results, per variant: median achieved rate, average latency and p50/p95/p99/p99.9, with
every run's p99 shown.

## Example results (2026-10-25, one laptop, JDK 17, 10M records, 5 reps)

**Consumer, fetch records/s (median):**

| heap | NoAgent | master | dense-store stack | trace-segment stack | both stacks |
|---|---|---|---|---|---|
| 256m | 1447k | 288k | 301k (+4.6%) | 326k (+13.2%) | 331k (+15.0%) |
| 128m | 1437k | 275k | 288k (+4.7%) | 308k (+12.2%) | 309k (+12.6%) |
| 64m | 1412k | 229k | 239k (+4.2%) | 256k (+11.7%) | 260k (+13.6%) |

- Runs for different builds don't overlap; at 256m, master spans 275–294k and both stacks 325–337k.
- The tracer adds about 2.8 µs per record on master.
- Skipping Data Streams work when DSM is off adds a further ~6.6%.
- The producer at a fixed 100k records/s showed no difference between agent builds (p99 4–5 ms).

**Caveats:** single machine; laptop CPU frequency and core placement vary between JVM starts. Use
dedicated hosts for gating decisions.
