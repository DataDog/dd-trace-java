#!/usr/bin/env bash
#
# Multi-tenant variant of run.sh: TENANTS copies of Spring PetClinic in one JVM, each in its own
# class loader on its own port (src/MultiTenant.java), as an app server hosting several webapps.
# Each tenant has its own copies of the framework classes, so a late transformation matches and
# invalidates them once per tenant, all at the same moment.
#
# Usage:
#   DD_AGENT=<path/to/dd-java-agent.jar> ./run-multitenant.sh <arm> [extra JVM flags...]
#
# Arms:
#   late      no agent at startup; the tracer is attached to the running, warm server at the trigger
#             (as SSI attach mode does), and retransforms the classes it matches
#   baseline  the tracer instruments from the start; nothing happens at the trigger
#
# Extra JVM flags model the server, e.g. -XX:ReservedCodeCacheSize=64m for a tight code cache.
#
# Environment:
#   DD_AGENT  tracer jar (required)
#   TENANTS   number of tenants (default 4); the load (8 connections) is spread across them
#   TRIGGER   uptime in seconds to attach at (default 120, after every tenant is up and warm)
#   PETCLINIC, JAVA_HOME, TAG as for run.sh
#
# Besides run.sh's output, writes build/out/<name>-codecache.txt: code-cache occupancy per code heap
# before and after the trigger, and any CodeCacheFull events (compilation stops when one fires).

set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bench="$(cd "$here/.." && pwd)"
arm="${1:?usage: DD_AGENT=<agent.jar> ./run-multitenant.sh <late|baseline> [jvm flags...]}"
shift
: "${DD_AGENT:?set DD_AGENT to a dd-java-agent jar}"

java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
java_home="$("$java" -XshowSettings:properties -version 2>&1 | awk -F' = ' '/java.home/{print $2}')"
spec="$("$java" -XshowSettings:properties -version 2>&1 | awk -F' = ' '/java.specification.version/{print $2}')"
if [ "${spec%%.*}" -lt 17 ] 2>/dev/null || [ "${spec#1.}" != "$spec" ]; then
  echo "ERROR: needs a JDK 17+ (found $spec at $java_home); set JAVA_HOME" >&2
  exit 1
fi

tenants="${TENANTS:-4}"
trigger="${TRIGGER:-120}"
load_seconds=$((trigger + 120))
first_port="${PETCLINIC_PORT:-8201}"
stub_port="${PETCLINIC_STUB_PORT:-8137}"
out="$here/build/out"
mkdir -p "$out"
name="$arm-t$tenants${TAG:-}"

petclinic="${PETCLINIC:-$(bash "$bench/fetch-petclinic.sh")}"

# compilations of every length, and code-cache occupancy every second
sed -e 's|<setting name="threshold" control="compiler-compilation-threshold">1000 ms</setting>|<setting name="threshold" control="compiler-compilation-threshold">0 ms</setting>|' \
  -e '/<event name="jdk.CodeCacheStatistics">/,/<\/event>/ s|<setting name="period">[^<]*</setting>|<setting name="period">1 s</setting>|' \
  "$java_home/lib/jfr/default.jfc" > "$out/multitenant.jfc"

case "$arm" in
  late) agent_flags=() ;;
  baseline) agent_flags=("-javaagent:$DD_AGENT") ;;
  *) echo "unknown arm: $arm" >&2; exit 2 ;;
esac

# A previous run's stub can take a moment to release the port, so wait briefly before giving up.
for _ in $(seq 1 50); do nc -z localhost "$stub_port" >/dev/null 2>&1 || break; sleep 0.2; done
if nc -z localhost "$stub_port" >/dev/null 2>&1; then
  echo "ERROR: port $stub_port is in use; set PETCLINIC_STUB_PORT" >&2
  exit 1
fi
"$java" "$bench/agent-stub/AgentStub.java" "$stub_port" "$bench/agent-stub/agent-info.json" > "$out/$name-stub.log" 2>&1 &
stub_pid=$!
app_pid=""
trap 'kill $stub_pid ${app_pid:-} 2>/dev/null || true' EXIT
for _ in $(seq 1 100); do curl -sf -o /dev/null "http://127.0.0.1:$stub_port/info" && break; sleep 0.1; done

# The tracer's settings go in as system properties at startup; after a late attach, it reads them
# when it initializes.
"$java" -Xmx2g ${agent_flags[@]+"${agent_flags[@]}"} "$@" \
  -Ddd.trace.agent.port="$stub_port" -Ddd.service=petclinic-multitenant \
  -XX:StartFlightRecording:settings="$out/multitenant.jfc",filename="$out/$name.jfr",dumponexit=true \
  "$here/src/MultiTenant.java" "$petclinic" "$tenants" "$first_port" > "$out/$name-app.log" 2>&1 &
app_pid=$!
last_port=$((first_port + tenants - 1))
until curl -s -o /dev/null "localhost:$last_port/"; do
  kill -0 "$app_pid" 2>/dev/null || { echo "ERROR: server exited; see $out/$name-app.log" >&2; exit 1; }
  sleep 0.2
done
if grep -q '\[multitenant\] tenant on port' "$out/$name-app.log"; then
  echo "ERROR: a tenant failed to start; see $out/$name-app.log" >&2
  exit 1
fi
ready="$(ps -o etime= -p "$app_pid" | tr -d ' ')"
echo "$name: ready after $ready" | tee "$out/$name-ready.txt"

bases=""
for p in $(seq "$first_port" "$last_port"); do bases="${bases:+$bases,}http://localhost:$p"; done
"$java" "$here/src/Load.java" "$bases" 8 "$load_seconds" \
  "/owners?lastName=" /owners/1 /owners/3 /vets.html /owners/find "/owners?lastName=Davis" \
  /owners/2/pets/2/visits/new / > "$out/$name-load.csv" &
load_pid=$!

if [ "$arm" = late ]; then
  # attach at `trigger` seconds of the server's uptime
  parts="$(ps -o etime= -p "$app_pid" | tr -d ' ')"
  up=$(echo "$parts" | awk -F: '{s=0; for (i=1;i<=NF;i++) s=s*60+$i; print s}')
  if [ "$up" -ge "$trigger" ]; then
    echo "ERROR: the server took ${up}s to start, past the ${trigger}s trigger; raise TRIGGER" >&2
    exit 1
  fi
  sleep $((trigger - up))
  echo "$name: attaching at ${trigger}s"
  "$java" "$here/src/Attach.java" "$app_pid" "$DD_AGENT" >> "$out/$name-app.log" 2>&1 \
    || echo "WARNING: attach failed; see $out/$name-app.log" >&2
fi
wait "$load_pid"
kill "$app_pid"
wait "$app_pid" 2>/dev/null || true
app_pid=""

python3 -I "$here/analyze.py" "$out" "$name" "$java_home/bin/jfr" "$trigger"
python3 -I "$here/analyze-codecache.py" "$out" "$name" "$java_home/bin/jfr" "$trigger" \
  | tee "$out/$name-codecache.txt"
