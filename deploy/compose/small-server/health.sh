#!/usr/bin/env bash
set -euo pipefail
deadline=$((SECONDS + 180))
urls=(
  http://127.0.0.1:18848/nacos/v3/admin/core/state/readiness
  http://127.0.0.1:8080/actuator/health
  http://127.0.0.1:8081/actuator/health/readiness
  http://127.0.0.1:8092/health
  http://127.0.0.1:18090/health
  http://127.0.0.1:19000/minio/health/live
)
while (( SECONDS < deadline )); do
  failed=0
  for url in "${urls[@]}"; do
    curl --fail --silent --max-time 2 "$url" > /dev/null || failed=1
  done
  if (( failed == 0 )); then
    echo 'Concordia application endpoints are healthy.'
    exit 0
  fi
  sleep 2
done
echo 'Concordia health check timed out.' >&2
/opt/concordia/bin/ccw-compose ps
exit 1
