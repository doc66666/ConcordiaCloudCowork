#!/usr/bin/env bash
set -Eeuo pipefail
BASE=${INTEGRATED_BASE:?INTEGRATED_BASE must be supplied by the lifecycle}
FROZEN=${INTEGRATED_FROZEN_TOOLS:?INTEGRATED_FROZEN_TOOLS must be supplied by the lifecycle}
REPO="$BASE/repo"
export JAVA_HOME="$BASE/tools/jdk21"
export PATH="$JAVA_HOME/bin:$BASE/tools/maven/bin:$BASE/tools/node22/bin:$PATH"
export MAVEN_OPTS='-Xmx256m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2 -Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts'
export NODE_OPTIONS='--max-old-space-size=384'
export TMPDIR="${INTEGRATED_RUN_DIR:?}/tmp"
mkdir -p "$TMPDIR"
export MAVEN_OPTS="$MAVEN_OPTS -Djava.io.tmpdir=$TMPDIR"
export npm_config_cache="$BASE/tools/npm-cache"
export COLLAB_CONTENT_IT=false COLLAB_PROCESS_IT=false COLLAB_AFFINITY_IT=false COLLAB_LOAD_TEST=false
# Maven does not automatically use HTTP_PROXY. Use the provided execution proxy
# without exposing credentials or changing global settings/trust policy.
python - "$BASE/tools/maven-settings.xml" <<'PY'
import os,sys,urllib.parse,xml.sax.saxutils as x
u=urllib.parse.urlsplit(os.environ.get('HTTPS_PROXY') or os.environ.get('HTTP_PROXY') or '')
if u.username or u.password: raise RuntimeError('Refusing to persist proxy credentials')
proxy=f'<proxies><proxy><id>task-runtime</id><active>true</active><protocol>http</protocol><host>{x.escape(u.hostname)}</host><port>{u.port or 80}</port><nonProxyHosts>localhost|127.0.0.1</nonProxyHosts></proxy></proxies>' if u.hostname else ''
open(sys.argv[1],'w').write('<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">'+proxy+'</settings>')
PY
mvn_args=(-B -ntp -s "$BASE/tools/maven-settings.xml" "-Dmaven.repo.local=$BASE/tools/m2-repository" -Dmaven.artifact.threads=2)
mockito_agent="$BASE/tools/m2-repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar"
# Startup instrumentation avoids unsupported external self-attachment; assertions unchanged.
test_args=(-DforkCount=1 -DreuseForks=true "-DargLine=-Xmx384m -XX:MaxDirectMemorySize=128m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError -javaagent:$mockito_agent")
export COLLAB_CONTENT_IT=true
export COLLAB_LOG_TEST_REDIS_ADDRESS=redis://127.0.0.1:16380
export COLLAB_LOG_TEST_REDIS_PASSWORD=123456
case "$1" in
 diagnostic-pg) export COLLAB_DIAGNOSTIC_PG_IT=true; export COLLAB_DIAGNOSTIC_PG_TOKEN="it-revalidation-diagnostics";
   "$BASE/tools/postgres/bin/psql" -h 127.0.0.1 -p 15433 -U collab_app -d collaboration -v ON_ERROR_STOP=1 -c "COMMENT ON DATABASE collaboration IS 'diagnostic-revalidation:$COLLAB_DIAGNOSTIC_PG_TOKEN'";
   cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=LoadPersistenceDiagnosticsPostgresTest test;;
 transaction-pg) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=DocumentArchiveTransactionPostgresTest test;;
 diagnostic-early-exit|diagnostic-invalid-report)
   export COLLAB_LOAD_TEST=true; export REVALIDATION_DRIVER_FAILURE="${1#diagnostic-}";
   cd "$REPO/backend/services/collaboration-service";
   exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dcloud.conservative-jvm=false "-Dcloud.mockito-agent=$mockito_agent" -Dtest=DocumentClusterLoadTest "-Dload.original-script=$FROZEN/revalidation-fault-driver.mjs" "-Dload.router-script=$FROZEN/experiment-router.mjs" -Dload.driver=original -Dload.nodes=2 -Dload.processors=2 -Dload.external-container-sampling=true -Dload.routing=affinity -Dload.cases=hot16-50 -Dload.seconds=5 -Dload.warmup-seconds=0 -Dload.diagnostic-seconds=10 -Dload.wakeup=true test;;
 redis) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=DocumentUpdateDedupRedisTest test;;
 storage) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=DocumentArchiveBatchIntegrationTest,DocumentSnapshotIntegrationTest,DocumentStoreMetricsIntegrationTest test;;
 content) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=DocumentContentClusterTest,DocumentRecoveryIntegrationTest,DocumentDeletionIntegrationTest,DocumentPresenceIntegrationTest test;;
 real-core) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=RealCoreDocumentFlowTest test;;
 process-fault) export COLLAB_PROCESS_IT=true; cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dcloud.conservative-jvm=true "-Dcloud.mockito-agent=$mockito_agent" -Dtest=DocumentProcessClusterTest test;;
 affinity-fault) export COLLAB_AFFINITY_IT=true; cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dcloud.conservative-jvm=true "-Dcloud.mockito-agent=$mockito_agent" -Dtest=DocumentAffinityFailureTest test;;
 load-*)
   [[ "$1" =~ ^load-(affinity|spread)-(hot16-50|hot100-100|hot32-200)-([0-9]+)$ ]] || exit 2
   routing=${BASH_REMATCH[1]}; scenario=${BASH_REMATCH[2]}; seconds=${BASH_REMATCH[3]}
   (( seconds >= 5 && seconds <= 600 )) || exit 2
   if [[ $scenario == hot250-25 || $scenario == hot500-* ]]; then (( seconds <= 60 )) || exit 2; fi
   conservative_jvm=true
   if [[ ${INTEGRATED_ORIGINAL_HEAPS:-false} == true ]]; then conservative_jvm=false; fi
   snapshot_seconds=${INTEGRATED_SNAPSHOT_CONVERGENCE_SECONDS:-0}
   [[ $snapshot_seconds =~ ^[0-9]+$ ]] && (( snapshot_seconds <= 60 )) || exit 2
   driver=${INTEGRATED_LOAD_DRIVER:-original}; shards=${INTEGRATED_LOAD_SHARDS:-2}; worker_heap=${INTEGRATED_WORKER_HEAP_MIB:-256}
   [[ $driver == original || $driver == sharded ]] || exit 2
   [[ $shards == 2 ]] || exit 2
   [[ $worker_heap == 256 ]] || exit 2
   export COLLAB_LOAD_TEST=true
   cd "$REPO/backend/services/collaboration-service"
   touch "$INTEGRATED_RUN_DIR/load-start.marker"
   mvn "${mvn_args[@]}" "${test_args[@]}" "-Dcloud.conservative-jvm=$conservative_jvm" "-Dcloud.mockito-agent=$mockito_agent" -Dtest=DocumentClusterLoadTest "-Dload.snapshot-convergence-seconds=$snapshot_seconds" "-Dload.driver=$driver" "-Dload.shards=$shards" "-Dload.worker-heap-mib=$worker_heap" "-Dload.original-script=$FROZEN/cluster-load.mjs" "-Dload.router-script=$FROZEN/experiment-router.mjs" "-Dload.sharded-script=$FROZEN/sharded/cluster-load-sharded.mjs" -Dload.nodes=2 -Dload.processors=2 -Dload.external-container-sampling=true "-Dload.routing=$routing" "-Dload.cases=$scenario" "-Dload.seconds=$seconds" -Dload.warmup-seconds=5 -Dload.wakeup=true test
   node "$FROZEN/check-cloud-result.mjs" target/cluster-load "$INTEGRATED_RUN_DIR/load-start.marker" | tee "$INTEGRATED_RUN_DIR/load-validity.json"
   node "$FROZEN/check-integrated-slo.mjs" "$INTEGRATED_RUN_DIR/load-validity.json" | tee "$INTEGRATED_RUN_DIR/load-slo.json"
   ;;
 *) echo 'Unsupported phase'; exit 2;;
esac
