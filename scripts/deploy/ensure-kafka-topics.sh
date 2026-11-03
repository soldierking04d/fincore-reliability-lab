#!/usr/bin/env bash
# Broker 关闭了自动建 Topic。发布时补建并核对，避免换卷后应用只能持续超时。
# 只创建缺失的 Topic，不修改已有 Topic 的分区或数据。
set -euo pipefail

kafka_container="${1:?用法：ensure-kafka-topics.sh Kafka容器名}"
topics=(settlement.commands.v1 settlement.events.v1 matching.events.v1 spot.delivery.commands.v1)
kafka_topics=/opt/kafka/bin/kafka-topics.sh

for topic in "${topics[@]}"; do
  docker exec "$kafka_container" "$kafka_topics" --bootstrap-server localhost:9092 \
    --create --if-not-exists --partitions 8 --replication-factor 1 --topic "$topic" >/dev/null
done

existing="$(docker exec "$kafka_container" "$kafka_topics" --bootstrap-server localhost:9092 --list)"
for topic in "${topics[@]}"; do
  grep -qx "$topic" <<<"$existing" || { echo "缺少 Kafka Topic：$topic" >&2; exit 1; }
done
echo "Kafka Topic 核对通过：${#topics[@]} 个"
