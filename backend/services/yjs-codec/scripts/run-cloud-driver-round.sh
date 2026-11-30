#!/usr/bin/env bash
# INNER phase only: the reviewed cloud lifecycle starts/stops isolated dependencies,
# freezes this script plus ALL imported JS, and supervises the entire descendant tree.
# No standalone service startup, automatic retry, workload escalation, or source changes.
set -Eeuo pipefail
[[ $(uname -s) == Linux ]] || { echo 'Cloud Linux only; do not run on the local Windows/WSL development machine.' >&2; exit 2; }
BASE=${INTEGRATED_BASE:?Use the protected lifecycle, not this script alone}
RUN=${INTEGRATED_RUN_DIR:?Missing unique lifecycle directory}
FROZEN=${INTEGRATED_FROZEN_TOOLS:?Missing frozen tool inventory}
round=${1:?Round ID required}
case "$round" in smoke-a|smoke-b|a1|b1|b2|a2) ;; *) echo 'Unplanned round rejected' >&2; exit 2;; esac
export JAVA_HOME="$BASE/tools/jdk21"
export PATH="$JAVA_HOME/bin:$BASE/tools/maven/bin:$BASE/tools/node22/bin:$PATH"
export MAVEN_OPTS='-Xmx256m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2 -Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts'
export NODE_OPTIONS='--max-old-space-size=256'
export INTEGRATED_WORKER_PROFILE=false
[[ $(node -p 'process.versions.node.split(".")[0]') == 22 ]] || exit 2
java -version 2>&1 | head -n 1 | grep -Eq '"21(\.|")' || exit 2
for file in check-cloud-result.mjs cloud-acceptance.mjs cloud-driver-comparison.mjs cluster-load.mjs experiment-router.mjs sharded/cluster-load-sharded.mjs; do
  [[ -f "$FROZEN/$file" ]] || { echo "Missing frozen dependency: $file" >&2; exit 2; }
done
REPO="$BASE/repo"
MODULE="$REPO/backend/services/collaboration-service"
OUT="$RUN/comparison"
mkdir "$OUT"
marker="$OUT/start.marker"
node "$FROZEN/cloud-driver-comparison.mjs" plan "$round" > "$OUT/expected.json"
export COMPARISON_EXPECTED="$OUT/expected.json"
export COMPARISON_SOURCE_SHA
COMPARISON_SOURCE_SHA=$(git -C "$REPO" rev-parse HEAD)
[[ -z $(git -C "$REPO" status --porcelain) ]] || { echo 'Commit reviewed test adapters before freeze; source must be clean.' >&2; exit 2; }
node --input-type=module -e '
  import fs from "node:fs";
  console.log(JSON.stringify({schemaVersion:1,sourceSha:process.env.COMPARISON_SOURCE_SHA,sourceDirty:false,
    plan:JSON.parse(fs.readFileSync(process.env.COMPARISON_EXPECTED,"utf8"))},null,2));
' > "$OUT/round.json"
driver=original
case "$round" in smoke-b|b1|b2) driver=sharded;; esac
case "$round" in smoke-*) scenario=hot16-50; seconds=20;; *) scenario=hot100-100; seconds=60;; esac
export TMPDIR="$RUN/tmp"
mkdir -p "$TMPDIR"
export MAVEN_OPTS="$MAVEN_OPTS -Djava.io.tmpdir=$TMPDIR"
export SHARDED_CODEC_ROOT="$REPO/backend/services/yjs-codec"
export COLLAB_CONTENT_IT=true COLLAB_LOAD_TEST=true COLLAB_PROCESS_IT=false COLLAB_AFFINITY_IT=false
export COLLAB_LOG_TEST_REDIS_ADDRESS=redis://127.0.0.1:16380
export COLLAB_LOG_TEST_REDIS_PASSWORD=123456
# No installation or proxy/credential changes inside a measured round.
settings="$BASE/tools/maven-settings.xml"
agent="$BASE/tools/m2-repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar"
[[ -f "$settings" && -f "$agent" ]] || { echo 'Prepare Maven settings/dependencies before freeze.' >&2; exit 2; }
command -v timeout >/dev/null
cd "$MODULE"
touch "$marker"
command_status=125
finish() {
  # Called on normal completion and shell failure. Outer hard kill can prevent a
  # finalizer: missing acceptance then means UNKNOWN, never PASS.
  local shell_status=$? gate_status=0
  trap - EXIT
  if (( command_status == 125 && shell_status != 0 )); then command_status=$shell_status; fi
  node --max-old-space-size=192 "$FROZEN/check-cloud-result.mjs" target/cluster-load "$marker" \
    --execution-exit-code "$command_status" --expected "$OUT/expected.json" \
    > "$OUT/acceptance.json" || gate_status=$?
  printf '%s\n' "$command_status" > "$OUT/command-exit-code.txt"
  if (( shell_status != 0 )); then exit "$shell_status"; fi
  if (( command_status != 0 )); then exit "$command_status"; fi
  exit "$gate_status"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
cmd=(mvn -B -ntp -s "$settings" "-Dmaven.repo.local=$BASE/tools/m2-repository"
  -Dmaven.artifact.threads=2 -DforkCount=1 -DreuseForks=true
  "-DargLine=-Xmx384m -XX:MaxDirectMemorySize=128m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError -javaagent:$agent"
  -Dtest=DocumentClusterLoadTest -Dcloud.conservative-jvm=true "-Dcloud.mockito-agent=$agent"
  "-Dbenchmark.node=$BASE/tools/node22/bin/node"
  "-Dload.driver=$driver" -Dload.shards=2 -Dload.worker-heap-mib=256
  "-Dload.original-script=$FROZEN/cluster-load.mjs" "-Dload.router-script=$FROZEN/experiment-router.mjs"
  "-Dload.sharded-script=$FROZEN/sharded/cluster-load-sharded.mjs"
  -Dload.nodes=2 -Dload.processors=2 -Dload.external-container-sampling=true
  -Dload.routing=affinity "-Dload.cases=$scenario" "-Dload.seconds=$seconds"
  -Dload.warmup-seconds=5 -Dload.mixed=false -Dload.wakeup=true -Dload.trace=false -Dload.profile=false
  -Dload.snapshot-convergence-seconds=0 -Dload.diagnostic-seconds=10 test)
printf '%q ' "${cmd[@]}" > "$OUT/command.txt"
printf '\n' >> "$OUT/command.txt"
if timeout --signal=TERM --kill-after=15s 360s "${cmd[@]}" > "$OUT/command.log" 2>&1; then
  command_status=0
else
  command_status=$?
fi
exit 0
