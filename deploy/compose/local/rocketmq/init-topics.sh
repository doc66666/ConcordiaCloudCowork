#!/usr/bin/env bash
# 在 deploy/compose/local 目录运行；只创建/更新本项目的学习资源。
set -euo pipefail
for topic in permission-events ccw-mq-learning; do
  docker compose --profile mq exec -T mq-broker sh mqadmin updateTopic \
    -n mq-namesrv:9876 -b 127.0.0.1:10911 -t "$topic" \
    -r 4 -w 4 -a '+message.type=NORMAL'
done
for group in ccw-mq-learning-consumer ccw-mq-learning-collab-node-a ccw-mq-learning-collab-node-b ccw-permission-collab-node-a ccw-permission-collab-node-b; do
  docker compose --profile mq exec -T mq-broker sh mqadmin updateSubGroup \
    -n mq-namesrv:9876 -b 127.0.0.1:10911 -g "$group"
done
