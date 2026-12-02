#!/usr/bin/env bash
# Late-attach benchmark: starts a consumer with no agent, lets it warm up, attaches each variant's
# agent to the running JVM, and keeps consuming past the consumer's next periodic metadata refresh.
# It records throughput per second and the JIT's invalidations, to show what attaching costs a
# warm application and whether anything throws compiled code away again later, after warm-up.
#
#   ./run-late-attach.sh NoAgent master=path/a.jar candidate=path/b.jar ...
#
# Needs the broker and the prefilled topic from broker.sh / prefill.sh. NoAgent runs the same
# consumer without attaching, as the drift baseline.
#
# Each run writes, under RESULTS_DIR/runs:
#   <tag>.csv       throughput per second of JVM uptime
#   <tag>.events    when the attach landed, and RecordHeaderAccess state changes (#13737 only)
#   <tag>.jit       -XX:+PrintCompilation output (made-not-entrant lines are the invalidations)
#   <tag>.metadata  the consumer's metadata updates (Kafka's DEBUG log), in JVM uptime ms
#
# Env: WORKLOAD (consumer, or enricher: append a few bytes to each record and produce it, as
# Enricher.java does, so more is inlined around extraction), ATTACH_AFTER (60, seconds of warm-up
# before attaching), DURATION (480, seconds per run; it must reach past ATTACH_AFTER +
# METADATA_MAX_AGE_MS to see the refresh), METADATA_MAX_AGE_MS (300000, Kafka's default), HEAP
# (256m), REPS (3), RESULTS_DIR. The consumer's JDK is the one
# common.sh picks; the kafka-clients-3.8 instrumentation needs 17+.
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/common.sh"
require_kafka
[ "$#" -gt 0 ] || { echo "usage: $0 NoAgent label=agent.jar ..." >&2; exit 1; }

attach_after="${ATTACH_AFTER:-60}"
duration="${DURATION:-480}"
max_age="${METADATA_MAX_AGE_MS:-300000}"
heap="${HEAP:-256m}"
workload="${WORKLOAD:-consumer}"
case "$workload" in
  consumer | enricher) ;;
  *) log "ERROR: WORKLOAD must be consumer or enricher, not '$workload'"; exit 1 ;;
esac
kafka_topics() { "$KAFKA_HOME/bin/kafka-topics.sh" --bootstrap-server "$BOOTSTRAP" "$@"; }
if [ $((attach_after * 1000 + max_age)) -ge $((duration * 1000)) ]; then
  log "ERROR: DURATION ($duration s) must exceed ATTACH_AFTER + METADATA_MAX_AGE_MS" \
    "($attach_after s + $max_age ms) to reach the first refresh after the attach"
  exit 1
fi

results="${RESULTS_DIR:-$WORK_DIR/results/late-attach-$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$results/runs"

# Kafka's metadata updates, at DEBUG, timed in ms since log4j started (%r). The consumer logs its
# JVM uptime through the same logger at startup, so the analysis can shift %r onto uptime.
log4j_config="$results/late-attach-log4j.properties"
cat > "$log4j_config" <<'EOF'
log4j.rootLogger=WARN, stderr
log4j.appender.stderr=org.apache.log4j.ConsoleAppender
log4j.appender.stderr.layout=org.apache.log4j.PatternLayout
log4j.appender.stderr.layout.ConversionPattern=[%d] %p %m (%c)%n
log4j.appender.stderr.Target=System.err
log4j.logger.org.apache.kafka.clients.Metadata=DEBUG, metadata
log4j.additivity.org.apache.kafka.clients.Metadata=false
log4j.appender.metadata=org.apache.log4j.FileAppender
log4j.appender.metadata.File=${late.attach.metadata.file}
log4j.appender.metadata.layout=org.apache.log4j.PatternLayout
log4j.appender.metadata.layout.ConversionPattern=%r %m%n
EOF

{
  echo "workload=$workload attach_after=$attach_after duration=$duration metadata_max_age_ms=$max_age heap=$heap"
  java -version 2>&1 | head -1
  for v in "$@"; do echo "variant $v"; done
} > "$results/config.txt"

# Without an Agent on TRACE_AGENT_PORT, every trace send would fail. Unless something already
# listens there, start the shared Agent stub (../agent-stub), which serves a real Agent's /info so the
# tracer computes client-side stats and drops unsampled traces as it would in production.
stub_pid=""
if ! (exec 3<>"/dev/tcp/127.0.0.1/$TRACE_AGENT_PORT") 2>/dev/null; then
  stub_dir="$script_dir/../agent-stub"
  java "$stub_dir/AgentStub.java" "$TRACE_AGENT_PORT" "$stub_dir/agent-info.json" \
    > "$results/agent-stub.log" 2>&1 &
  stub_pid=$!
  trap '[ -n "$stub_pid" ] && kill "$stub_pid" 2>/dev/null || true' EXIT
  for _ in $(seq 1 30); do
    (exec 3<>"/dev/tcp/127.0.0.1/$TRACE_AGENT_PORT") 2>/dev/null && break
    sleep 1
  done
  log "no Agent on port $TRACE_AGENT_PORT; started a stub (pid $stub_pid)"
fi

# JDK 21+ warns on a dynamically loaded agent unless it's allowed up front; earlier JDKs reject the
# flag.
java_major="$(java -XshowSettings:properties -version 2>&1 \
  | awk -F' = ' '/java.specification.version/ {print $2}')"
dynamic_agent_opt=""
if [ "${java_major%%.*}" -ge 21 ] 2>/dev/null; then
  dynamic_agent_opt="-XX:+EnableDynamicAgentLoading"
fi

variants=("$@")
n=${#variants[@]}
for rep in $(seq 1 "${REPS:-3}"); do
  rot=$(((rep - 1) % n))
  order=("${variants[@]:$rot}" "${variants[@]:0:$rot}")
  for v in "${order[@]}"; do
    parse_variant "$v"
    tag="r$rep-$VARIANT_LABEL"
    run="$results/runs/$tag"
    # The agent's settings go in as system properties at JVM start: the tracer reads them when it
    # initializes after the attach. -javaagent is dropped, since the agent arrives later.
    agent_props=""
    if [ "$VARIANT_JAR" != NoAgent ]; then
      agent_props="$(variant_opts "$VARIANT_JAR" | sed 's/-javaagent:[^ ]*//')"
    fi
    # The enricher writes to its own output topic, deleted after the run so output doesn't pile up
    # on disk across runs (retention alone runs only every 5 minutes).
    out_args=()
    out_topic=""
    if [ "$workload" = enricher ]; then
      out_topic="$ENRICH_TOPIC-late-$tag-$RANDOM"
      kafka_topics --create --topic "$out_topic" --partitions 1 --replication-factor 1 \
        --config file.delete.delay.ms=1000 >/dev/null
      out_args=("$out_topic")
    fi
    log "$tag: $workload, warm-up ${attach_after}s, then attach; run ${duration}s"
    # shellcheck disable=SC2086 # agent_props is a list of JVM options
    java "-Xms$heap" "-Xmx$heap" -XX:+PrintCompilation $dynamic_agent_opt \
      "-Xlog:gc:file=$run.gc" "-Dlog4j.configuration=file:$log4j_config" \
      "-Dlate.attach.metadata.file=$run.metadata" $agent_props \
      -cp "$KAFKA_HOME/libs/*" "$script_dir/LateAttachConsumer.java" \
      "$BOOTSTRAP" "$CONSUME_TOPIC" "$duration" "$max_age" "$run.csv" "$run.events" \
      ${out_args[@]+"${out_args[@]}"} > "$run.jit" 2> "$run.err" &
    pid=$!
    if [ "$VARIANT_JAR" != NoAgent ]; then
      sleep "$attach_after"
      if ! java "$script_dir/Attach.java" "$pid" "$VARIANT_JAR" >> "$run.err" 2>&1; then
        log "FAIL $tag: attach failed (see $run.err)"
      fi
    fi
    status=0
    wait "$pid" || status=$?
    if [ "$status" -ne 0 ]; then
      log "FAIL $tag: consumer exit $status (see $run.err)"
    fi
    if [ -n "$out_topic" ] && ! kafka_topics --delete --topic "$out_topic" >/dev/null 2>&1; then
      log "ERROR $tag: could not delete output topic $out_topic; stopping"
      exit 1
    fi
  done
done
if [ -n "$stub_pid" ]; then
  # What the stub received, per endpoint: a variant whose traces never arrived would show up here.
  curl -fsS "http://127.0.0.1:$TRACE_AGENT_PORT/_stats" > "$results/agent-stub-stats.txt" 2>/dev/null || true
fi
log "results: $results"
java "$script_dir/AnalyzeLateAttach.java" "$results"
