#!/usr/bin/env bash
#
# Measures the re-warmup cost of retransforming already-loaded, hot classes: Spring PetClinic under
# steady load, with a trigger at 60 s of JVM uptime, well after warmup. Prints per-second throughput
# joined with JFR deoptimization and compilation counts, and a lost-work summary.
#
# Usage:
#   DD_AGENT=<path/to/dd-java-agent.jar> ./run.sh <arm> [extra JVM flags...]
#
# Arms:
#   baseline      the tracer instruments from the start; nothing happens at the trigger
#   deferred      dd.experimental.defer.integrations.until=60s: the tracer retransforms the classes
#                 it deferred (the real late-transformation feature)
#   control       the tracer from the start, plus src/retx/RetransformAgent.java retransforming
#                 loaded Spring, Tomcat and Thymeleaf classes with identical bytes, in one call
#   control-each  the same, one retransformClasses call per class
#
# Environment:
#   DD_AGENT      tracer jar (required), e.g. from ./gradlew :dd-java-agent:shadowJar
#   PETCLINIC     PetClinic jar; defaults to ../fetch-petclinic.sh (pinned commit, extracted jar)
#   JAVA_HOME     a JDK 17+ (PetClinic 3.x needs 17); defaults to the java on PATH
#   TAG           suffix for output names, to keep runs apart
#   APP_CPUS      Linux only: CPUs for PetClinic, as for taskset -c (e.g. 0 or 0-1). Also sets
#                 -XX:ActiveProcessorCount to match, so compiler and GC threads are sized for them.
#   LOAD_CPUS     Linux only: CPUs for the load generator and Agent stub, kept apart from APP_CPUS
#
# Requires: a JDK 17+, curl, nc, python3. Output goes to build/out/.

set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bench="$(cd "$here/.." && pwd)"
arm="${1:?usage: DD_AGENT=<agent.jar> ./run.sh <baseline|deferred|control|control-each> [jvm flags...]}"
shift
: "${DD_AGENT:?set DD_AGENT to a dd-java-agent jar}"

java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
java_home="$("$java" -XshowSettings:properties -version 2>&1 | awk -F' = ' '/java.home/{print $2}')"
spec="$("$java" -XshowSettings:properties -version 2>&1 | awk -F' = ' '/java.specification.version/{print $2}')"
if [ "${spec%%.*}" -lt 17 ] 2>/dev/null || [ "${spec#1.}" != "$spec" ]; then
  echo "ERROR: needs a JDK 17+ (found $spec at $java_home); set JAVA_HOME" >&2
  exit 1
fi

out="$here/build/out"
mkdir -p "$out" "$here/build/retx"
name="$arm${TAG:-}"
trigger=60
load_seconds=150
port="${PETCLINIC_PORT:-8091}"
stub_port="${PETCLINIC_STUB_PORT:-8137}"

petclinic="${PETCLINIC:-$(bash "$bench/fetch-petclinic.sh")}"

# optional CPU pinning, so a restricted application doesn't share its CPUs with the load
app_pin=()
load_pin=()
cpu_flags=()
if [ -n "${APP_CPUS:-}" ] || [ -n "${LOAD_CPUS:-}" ]; then
  command -v taskset >/dev/null || { echo "ERROR: APP_CPUS/LOAD_CPUS need taskset (Linux)" >&2; exit 1; }
fi
if [ -n "${APP_CPUS:-}" ]; then
  app_pin=(taskset -c "$APP_CPUS")
  cpu_count="$(python3 -I -c 'import sys
n = 0
for part in sys.argv[1].split(","):
    lo, _, hi = part.partition("-")
    n += int(hi or lo) - int(lo) + 1
print(n)' "$APP_CPUS")"
  cpu_flags=("-XX:ActiveProcessorCount=$cpu_count")
fi
if [ -n "${LOAD_CPUS:-}" ]; then
  load_pin=(taskset -c "$LOAD_CPUS")
fi

# compilations of every length, not only those over the default 1 s threshold
sed 's|<setting name="threshold" control="compiler-compilation-threshold">1000 ms</setting>|<setting name="threshold" control="compiler-compilation-threshold">0 ms</setting>|' \
  "$java_home/lib/jfr/default.jfc" > "$out/warmup.jfc"

# the control arm's agent
if [ ! -f "$here/build/retx-agent.jar" ] || [ "$here/src/retx/RetransformAgent.java" -nt "$here/build/retx-agent.jar" ]; then
  "$java_home/bin/javac" -d "$here/build/retx" "$here/src/retx/RetransformAgent.java"
  printf 'Premain-Class: retx.RetransformAgent\nCan-Retransform-Classes: true\n' > "$here/build/retx-manifest.txt"
  "$java_home/bin/jar" cfm "$here/build/retx-agent.jar" "$here/build/retx-manifest.txt" -C "$here/build/retx" .
fi

case "$arm" in
  baseline) arm_flags=() ;;
  deferred) arm_flags=("-Ddd.experimental.defer.integrations.until=${trigger}s") ;;
  control | control-each)
    mode=""
    [ "$arm" = control-each ] && mode=";each"
    prefixes="org.springframework.web.,org.springframework.beans.,org.apache.catalina.,org.apache.coyote.,org.apache.tomcat.,org.thymeleaf."
    arm_flags=("-javaagent:$here/build/retx-agent.jar=$trigger;$prefixes$mode")
    ;;
  *) echo "unknown arm: $arm" >&2; exit 2 ;;
esac

# a local Agent stub, so a slow or missing Agent doesn't make the tracer hold traces in the heap
if nc -z localhost "$stub_port" >/dev/null 2>&1; then
  echo "ERROR: port $stub_port is in use; set PETCLINIC_STUB_PORT" >&2
  exit 1
fi
${load_pin[@]+"${load_pin[@]}"} "$java" "$bench/agent-stub/AgentStub.java" "$stub_port" "$bench/agent-stub/agent-info.json" > "$out/$name-stub.log" 2>&1 &
stub_pid=$!
app_pid=""
trap 'kill $stub_pid ${app_pid:-} 2>/dev/null || true' EXIT
for _ in $(seq 1 100); do curl -sf -o /dev/null "http://127.0.0.1:$stub_port/info" && break; sleep 0.1; done

${app_pin[@]+"${app_pin[@]}"} "$java" -Xmx1g ${cpu_flags[@]+"${cpu_flags[@]}"} -javaagent:"$DD_AGENT" ${arm_flags[@]+"${arm_flags[@]}"} "$@" \
  -Ddd.trace.agent.port="$stub_port" -Ddd.service=petclinic-rewarmup \
  -XX:StartFlightRecording:settings="$out/warmup.jfc",filename="$out/$name.jfr",dumponexit=true \
  -jar "$petclinic" --server.port="$port" > "$out/$name-app.log" 2>&1 &
app_pid=$!
until curl -s -o /dev/null "localhost:$port/"; do
  kill -0 "$app_pid" 2>/dev/null || { echo "ERROR: PetClinic exited; see $out/$name-app.log" >&2; exit 1; }
  sleep 0.2
done
ready="$(ps -o etime= -p "$app_pid" | tr -d ' ')"
echo "$name: ready after $ready${APP_CPUS:+ (app CPUs $APP_CPUS)}" | tee "$out/$name-ready.txt"

${load_pin[@]+"${load_pin[@]}"} "$java" "$here/src/Load.java" "http://localhost:$port" 8 "$load_seconds" \
  "/owners?lastName=" /owners/1 /owners/3 /vets.html /owners/find "/owners?lastName=Davis" \
  /owners/2/pets/2/visits/new / > "$out/$name-load.csv"
kill "$app_pid"
wait "$app_pid" 2>/dev/null || true
app_pid=""
grep -h '\[retx\]' "$out/$name-app.log" || true

python3 -I "$here/analyze.py" "$out" "$name" "$java_home/bin/jfr" "$trigger"
