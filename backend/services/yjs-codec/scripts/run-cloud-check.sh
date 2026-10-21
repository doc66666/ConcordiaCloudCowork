#!/usr/bin/env bash
# Linux/systemd/cgroup-v2 ONLY. One bounded command per invocation; no automatic capacity escalation.
set -Eeuo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../../.." && pwd -P)
module="$root/backend/services/collaboration-service"
compose="$root/deploy/compose/cloud-benchmark/compose.yml"
mode=${1:-}
[[ $EUID == 0 ]] || { echo "Run in the dedicated cloud checkout using sudo -E bash; root is needed for systemd limits."; exit 2; }
for command in systemd-run systemctl docker flock timeout java javac mvn node npm git; do
  command -v "$command" >/dev/null || { echo "Missing: $command"; exit 2; }
done
[[ -f /sys/fs/cgroup/cgroup.controllers ]] && grep -qw memory /sys/fs/cgroup/cgroup.controllers ||
  { echo "cgroup v2 memory controller required. Do not run an unbounded fallback."; exit 2; }
[[ $(java -XshowSettings:properties -version 2>&1 | awk '/java.specification.version =/ {print $3}') == 21 ]] ||
  { echo "Java 21 required (JDK, including javac)."; exit 2; }
[[ $(node -p 'process.versions.node.split(".")[0]') == 22 ]] || { echo "Node 22 required."; exit 2; }
docker compose version >/dev/null
docker info >/dev/null
exec 9>/run/lock/ccw-cloud-bench.lock
flock -n 9 || { echo "Another benchmark command is already running."; exit 2; }
mem_kib=$(awk '/MemAvailable:/ {print $2}' /proc/meminfo)
total_kib=$(awk '/MemTotal:/ {print $2}' /proc/meminfo)
(( total_kib >= 7864320 )) || { echo "This preset requires >=7.5 GiB total memory. Use a smaller reviewed budget, not an unchecked bypass."; exit 2; }
(( mem_kib >= 5767168 )) || { echo "Need at least 5.5 GiB MemAvailable before starting; found $mem_kib KiB."; exit 2; }
docker_root=$(docker info --format '{{.DockerRootDir}}')
for disk in "$root" "$docker_root"; do
  available=$(df -Pk "$disk" | awk 'NR==2 {print $4}')
  (( available >= 10485760 )) || { echo "Need 10 GiB free on checkout AND Docker filesystems: $disk"; exit 2; }
done
unit="ccw-bench-$(date -u +%Y%m%dT%H%M%S)-$$"
output="$root/backend/services/collaboration-service/target/cloud-runs/$unit"
mkdir -p "$output"
git -C "$root" rev-parse HEAD > "$output/source.txt"
git -C "$root" status --short >> "$output/source.txt"
git -C "$root" diff --binary > "$output/source.patch"
# Untracked source must have been included in the provided code bundle/commit; record names.
git -C "$root" ls-files --others --exclude-standard > "$output/untracked.txt"
{
  uname -a
  lscpu
  free -h
  df -h "$root" "$docker_root"
  java -version
  mvn -version
  node --version
  docker version
  systemctl --version
} > "$output/environment.txt" 2>&1
workdir="$module"
runtime=1200
node_bin=$(command -v node)
java_home=$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")
test_flags=("-DargLine=-Xmx384m -XX:MaxDirectMemorySize=128m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError"
            "-Dbenchmark.node=$node_bin" "-Dload.processors=2" "-Dload.external-container-sampling=true")
case "$mode" in
  deps)
    workdir="$root/backend/services/yjs-codec"
    command=(npm ci --no-audit --no-fund)
    ;;
  codec)
    workdir="$root/backend/services/yjs-codec"
    command=(npm test)
    ;;
  codec-typecheck)
    workdir="$root/backend/services/yjs-codec"
    command=(npm run build)
    ;;
  infra)
    command=(docker compose -f "$compose" up -d --wait --wait-timeout 120)
    ;;
  compile)
    command=(mvn -B -DskipTests test-compile)
    ;;
  unit)
    command=(mvn -B "${test_flags[@]}" test)
    ;;
  core-unit)
    workdir="$root/backend/services/core-service"
    command=(mvn -B "${test_flags[@]}" -Dtest=RealtimeRouteServiceTest,WsTicketServiceTest,WsTicketControllerTest test)
    ;;
  integration)
    command=(mvn -B "${test_flags[@]}"
      -Dtest=DocumentContentClusterTest,DocumentSnapshotIntegrationTest,DocumentArchiveBatchIntegrationTest,DocumentRecoveryIntegrationTest,DocumentDeletionIntegrationTest,DocumentPresenceIntegrationTest,DocumentStoreMetricsIntegrationTest test)
    ;;
  failover)
    command=(mvn -B "${test_flags[@]}" -Dtest=DocumentProcessClusterTest,DocumentAffinityFailureTest test)
    ;;
  load)
    routing=${2:-affinity}; load_case=${3:-hot16-50}; seconds=${4:-20}; wakeup=${5:-true}
    [[ $routing == affinity || $routing == spread ]] || { echo "routing: affinity|spread"; exit 2; }
    [[ $wakeup == true || $wakeup == false ]] || exit 2
    [[ $seconds =~ ^[0-9]+$ ]] && (( seconds >= 5 && seconds <= 600 )) || { echo "seconds: 5..600"; exit 2; }
    case "$load_case" in
      hot16-50|hot32-75|hot32-100|hot32-125|hot32-200|hot100-100|hot100-200|spread32-100|spread32-200|spread64-400|recovery16-50) ;;
      hot250-25|hot500-25) (( seconds <= 30 )) || { echo "Large fan-out cases capped at 30s."; exit 2; };;
      *) echo "Unsupported guarded load case"; exit 2;;
    esac
    runtime=$((seconds+480))
    command=(mvn -B "${test_flags[@]}" -Dtest=DocumentClusterLoadTest "-Dload.routing=$routing"
      "-Dload.cases=$load_case" "-Dload.seconds=$seconds" "-Dload.wakeup=$wakeup"
      -Dload.mixed=true -Dload.nodes=2 test)
    ;;
  *) echo "Usage: $0 deps|codec-typecheck|codec|infra|compile|unit|core-unit|integration|failover|load [affinity|spread] [case] [seconds] [true|false]"; exit 2;;
esac
if [[ $mode == integration || $mode == failover || $mode == load ]]; then
  for service in document-redis document-postgres yjs-codec; do
    id=$(docker compose -f "$compose" ps -q "$service")
    [[ -n $id && $(docker inspect -f '{{.State.Health.Status}}' "$id") == healthy ]] ||
      { echo "Dedicated dependency $service is not healthy. Run infra first."; exit 2; }
  done
fi
printf '%q ' "${command[@]}" > "$output/command.txt"
printf '\n' >> "$output/command.txt"
runner_pid=
stop_owned() {
  # Never pkill java/node, docker prune, FLUSHALL, or delete a shared volume.
  systemctl stop "$unit.service" >/dev/null 2>&1 || true
}
trap 'stop_owned' EXIT
trap 'exit 130' INT TERM
echo "Run evidence: $output"
systemd-run --quiet --unit="$unit" --wait --pipe \
  -p "WorkingDirectory=$workdir" -p MemoryAccounting=yes -p MemoryHigh=3500M -p MemoryMax=4G -p MemorySwapMax=0 \
  -p TasksMax=768 -p KillMode=control-group -p OOMPolicy=stop -p Nice=10 \
  -p LimitCORE=0 \
  -p "RuntimeMaxSec=${runtime}s" -p TimeoutStopSec=15s \
  --setenv="PATH=$PATH" --setenv="JAVA_HOME=$java_home" \
  --setenv="MAVEN_OPTS=-Xmx256m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2" \
  --setenv="NODE_OPTIONS=--max-old-space-size=1024" \
  --setenv="COLLAB_CONTENT_IT=$([[ $mode == integration ]] && echo true || echo false)" \
  --setenv="COLLAB_PROCESS_IT=$([[ $mode == failover ]] && echo true || echo false)" \
  --setenv="COLLAB_AFFINITY_IT=$([[ $mode == failover ]] && echo true || echo false)" \
  --setenv="COLLAB_LOAD_TEST=$([[ $mode == load ]] && echo true || echo false)" \
  "${command[@]}" > "$output/command.log" 2>&1 &
runner_pid=$!
low_samples=0
while kill -0 "$runner_pid" 2>/dev/null; do
  available=$(awk '/MemAvailable:/ {print $2}' /proc/meminfo)
  printf '%s mem_available_kib=%s\n' "$(date -u +%FT%TZ)" "$available" >> "$output/host.log"
  cat /proc/pressure/memory >> "$output/host.log"
  systemctl show "$unit.service" -p MemoryCurrent -p MemoryPeak -p Result >> "$output/unit.log" || true
  reason=
  if (( available < 1572864 )); then low_samples=$((low_samples+1)); else low_samples=0; fi
  if (( available < 1048576 || low_samples >= 2 )); then reason="HOST_MEMORY_HEADROOM"; fi
  for disk in "$root" "$docker_root"; do
    free_kib=$(df -Pk "$disk" | awk 'NR==2 {print $4}')
    (( free_kib >= 5242880 )) || reason="DISK_HEADROOM"
  done
  # Stats are outside the generator/JVM cgroup. This loop samples about every 5..10s.
  mapfile -t containers < <(timeout 4 docker compose -f "$compose" ps -aq)
  if (( ${#containers[@]} )); then
    timeout 4 docker stats --no-stream --format '{{json .}}' "${containers[@]}" >> "$output/containers.jsonl" 2>&1 || true
    states=$(timeout 4 docker inspect --format '{{.Name}} oom={{.State.OOMKilled}} status={{.State.Status}}' "${containers[@]}" || true)
    printf '%s\n' "$states" >> "$output/containers-state.log"
    if [[ $mode == infra || $mode == integration || $mode == failover || $mode == load ]]; then
      [[ $states != *oom=true* ]] || reason="CONTAINER_OOM"
      if [[ $mode != infra && $states == *status=exited* ]]; then reason="DEPENDENCY_EXITED"; fi
    fi
  fi
  if [[ -n $reason ]]; then
    printf '%s\n' "$reason" > "$output/ABORTED"
    stop_owned
    # Release only this dedicated project's memory; volumes/evidence are deliberately preserved.
    timeout 30 docker compose -f "$compose" stop >> "$output/cleanup.log" 2>&1 || true
    break
  fi
  sleep 5
done
status=0
wait "$runner_pid" || status=$?
systemctl show "$unit.service" -p Result -p MemoryPeak -p ExecMainStatus > "$output/unit-final.txt" || true
# Always retain all load verdicts, including Maven failure or protection abort.
# JSON output includes correctness, driver, SLO, PG and application cleanup independently.
[[ ! -f "$output/ABORTED" ]] || status=99
if [[ $mode == load ]]; then
  gate_status=0
  "$node_bin" --max-old-space-size=128 "$root/backend/services/yjs-codec/scripts/check-cloud-result.mjs" "$module/target/cluster-load" "$output/command.txt" \
    --execution-exit-code "$status" > "$output/acceptance.json" 2> "$output/acceptance.stderr.log" || gate_status=$?
  if (( status == 0 )); then status=$gate_status; fi
fi
echo "Exit=$status. Read $output/command.log and generated target reports."
exit "$status"
