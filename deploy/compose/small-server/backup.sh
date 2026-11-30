#!/usr/bin/env bash
# Manual, briefly disruptive backup for this single-machine demo deployment.
set -euo pipefail
umask 077
base=/opt/concordia
cc=$base/bin/ccw-compose
stamp=$(date -u +%Y%m%dT%H%M%SZ)
dest=$base/backups/$stamp
mkdir "$dest"
restart_needed=0
cleanup() {
  local result=$?
  trap - EXIT
  if [ "$restart_needed" = 1 ]; then
    "$cc" up -d > "$dest/restart.log" 2>&1 || { cat "$dest/restart.log"; exit 1; }
  fi
  exit "$result"
}
trap cleanup EXIT
for service in core collaboration chat codec postgres redis files mq-namesrv mq-broker nacos; do
  id=$("$cc" ps -q "$service")
  [ -n "$id" ] && [ "$(docker inspect -f '{{.State.Running}}' "$id")" = true ] || { echo "Service not running: $service"; exit 1; }
done
restart_needed=1
"$cc" stop --timeout 30 core collaboration chat codec
for db in concordia_core concordia_collab concordia_chat; do
  "$cc" exec -T postgres pg_dump -U postgres -Fc "$db" > "$dest/$db.dump"
  "$cc" exec -T postgres pg_restore --list < "$dest/$db.dump" > /dev/null
done
"$cc" stop --timeout 30 redis files mq-broker mq-namesrv nacos
for volume in redis_data file_data mq_store nacos_data; do
  source=$(docker volume inspect -f '{{.Mountpoint}}' "concordia-small_$volume")
  expected="/var/lib/docker/volumes/concordia-small_$volume/_data"
  [ "$(readlink -f "$source")" = "$expected" ] || { echo 'Unexpected volume location'; exit 1; }
  tar --sparse -czf "$dest/$volume.tar.gz" -C "$source" .
done
tar -czf "$dest/private-config.tar.gz" -C "$base" shared/runtime.env shared/keys compose
cp "$base/current/release-manifest.json" "$dest/release-manifest.json"
"$cc" stop --timeout 30 postgres
(cd "$dest" && sha256sum *.dump *.tar.gz > SHA256SUMS)
printf 'Complete local backup; contains credentials, keep private.\n' > "$dest/COMPLETE"
echo "Backup ready: $dest"
