#!/usr/bin/env bash
set -euo pipefail
[[ "$(id -u)" = 0 ]] || { echo 'Run with sudo.'; exit 1; }
cc=/opt/concordia/bin/ccw-compose
"$cc" config --quiet
"$cc" up -d --wait --wait-timeout 240 postgres redis files nacos mq-broker
python3 /opt/concordia/bin/init-nacos.py
"$cc" exec -T -e JAVA_OPT_EXT='-Xms24m -Xmx64m -XX:ActiveProcessorCount=1' mq-broker \
  sh mqadmin updateTopic -n mq-namesrv:9876 -b 127.0.0.1:10911 -t permission-events -r 1 -w 1 -a '+message.type=NORMAL'
"$cc" exec -T -e JAVA_OPT_EXT='-Xms24m -Xmx64m -XX:ActiveProcessorCount=1' mq-broker \
  sh mqadmin updateSubGroup -b 127.0.0.1:10911 -g ccw-permission-collab-concordia-single
"$cc" up -d
/opt/concordia/bin/health.sh
echo 'Private endpoints ready. Configure the public HTTPS entry using the deployment guide.'
