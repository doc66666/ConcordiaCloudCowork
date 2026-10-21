#!/usr/bin/env bash
set -Eeuo pipefail
BASE=${CONCORDIA_TEST_ROOT:?Set CONCORDIA_TEST_ROOT to the dedicated directory containing repo and tools}
REPO="$BASE/repo"
export JAVA_HOME="$BASE/tools/jdk21"
export PATH="$JAVA_HOME/bin:$BASE/tools/maven/bin:$BASE/tools/node22/bin:$PATH"
export MAVEN_OPTS='-Xmx256m -XX:MaxMetaspaceSize=192m -XX:ReservedCodeCacheSize=64m -XX:ActiveProcessorCount=2 -Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts'
export NODE_OPTIONS='--max-old-space-size=384'
export TMPDIR="$BASE/tools/tmp"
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
case "$1" in
 versions) java -version; javac -version; mvn -version; node --version; npm --version;;
 codec-deps) cd "$REPO/backend/services/yjs-codec"; exec npm ci --no-audit --no-fund;;
 codec-typecheck) cd "$REPO/backend/services/yjs-codec"; exec npm run build;;
 codec-unit) cd "$REPO/backend/services/yjs-codec"; exec node --import tsx --test --test-concurrency=1 test/codec.test.ts;;
 collaboration-compile) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" -DskipTests test-compile;;
 metrics-unit) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=DocumentMetricsTest test;;
 revalidation-unit) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=LoadPersistenceDiagnosticsTest,DocumentStageMetricsTest test;;
 node-tools) cd "$REPO/backend/services/yjs-codec"; exec node --max-old-space-size=192 --test --test-concurrency=1 scripts/sharded/candidate.test.mjs scripts/sharded/receive-batcher.test.mjs scripts/sharded/lifecycle.test.mjs scripts/cloud-result-gate.test.mjs;;
 collaboration-unit) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=DocumentReadCoalescingTest,DocumentCatchupSchedulingTest,DocumentWakeupTest,DocumentWriteAdmissionTest,DocumentSyncBatchTest,DocumentOptimizationTest,DocumentProgressTest,DocumentMetricsTest,RealtimeBinaryCodecTest,WsTicketServiceTest,DocumentSessionServiceTest,ConnectionRegistryTest,PermissionEventListenerTest test;;
 core-compile) cd "$REPO/backend/services/core-service"; exec mvn "${mvn_args[@]}" -DskipTests test-compile;;
 core-unit) cd "$REPO/backend/services/core-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=RealtimeRouteServiceTest,WsTicketServiceTest,WsTicketControllerTest test;;
 core-extra-unit) cd "$REPO/backend/services/core-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=CoreServiceApplicationTests,DocumentControllerTest,DocumentDeleteServiceTest,DocumentMoveServiceTest,DocumentServiceImplTest,InternalDocumentAccessControllerTest,AccessTokenBlacklistServiceTest,AccessTokenBlacklistValidatorTest,JwtServiceTest,RefreshSessionServiceTest,CredentialServiceImplTest,LookupCacheFailureTest,RedissonConfigTest,RocketMqConfigTest,ApiResponseTest,PermissionOutboxDispatcherTest,PermissionOutboxPublisherTest,PermissionOutboxServiceTest,WorkSpaceServiceImplTest,WorkspaceInvitationServiceImplTest,WorkspaceMemberServiceImplTest test;;
 collaboration-loopback-unit) cd "$REPO/backend/services/collaboration-service"; exec mvn "${mvn_args[@]}" "${test_args[@]}" -Dtest=YjsCodecClientTest,RealtimeServerTest test;;
 *) echo 'Only named versions/codec/compile/standalone-unit phases allowed'; exit 2;;
esac
