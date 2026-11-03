# 公开演示环境告警手册

告警规则在`infra/prometheus/alerts.yml`。`public-patrol`设计为每天09:20（北京时间）从外部巡检；需要先提交启用工作流，并验证仓库通知设置及实际送达。计划时间不是最迟通知承诺。

当前源码用两个规则组的存活标记和新鲜度约束查询；标记缺失不能当零告警。发布时同时更新规则、15秒评估周期、Nginx白名单和前端查询，再验证生产状态。

GitHub 会在仓库 60 天无活动后停用定时工作流。收到停用通知后，在 Actions 页面重新启用。

先看现场：

```bash
cd /opt/fincore-reliability-lab
sudo docker ps --format '{{.Names}} {{.Status}}' | grep fincore
curl -fsS http://127.0.0.1/health
```

## FinCoreAppDown

Prometheus 采集不到应用指标。查看 `app` 容器日志和内存，重启前先确认 PostgreSQL 与 Kafka 正常。

## FinCoreHeapHigh

堆使用率持续高于 90%。查看 GC 日志，保留 Heap Dump 后再决定是否重启。

## FinCoreDbPoolPending

请求持续等待数据库连接。云上连接池只有 6 个，先查慢 SQL 和长事务，不要直接调大连接池。

## FinCoreKafkaConsumerNoPartitions

至少一个消费者持续没有分区，或整个分区指标缺失。先核对Topic、消费者分组/订阅、重平衡和采集状态，不能直接断言都是Topic缺失。

```bash
sudo ./scripts/deploy/ensure-kafka-topics.sh fincore-reliability-lab-kafka-1
```

若根因确认为Topic缺失，补建后正常订阅者通常会重新分配分区。验证分区、发布计数和未决任务收敛，再按受控验收运行`scripts/verify-public-funds-chain.sh`，不要循环调用公网写实验。历史案例见[Topic缺失复盘](../postmortems/2026-11-01-kafka-topics-missing.md)。

## FinCoreKafkaProducerErrors

发送持续失败。先按上一节核对 Topic，再查 Broker 容器和磁盘空间。

## FinCoreOutboxPublishFailing

Outbox 发布失败。事件仍留在数据库里，不要手工改状态或删除记录。修好 Kafka 后确认 `fincore_outbox_published_total` 恢复增长。

## FinCoreOutboxBacklogStuck

待发布事件持续积压。查看发布线程是否在运行，再查 Kafka 是否变慢。

## FinCoreConsumerLagHigh

消费积压持续超过 1000 条。查看消费者是否报错，再查结算事务耗时。资金结果以数据库为准，不要重置 offset。

## 证书

证书是 Let's Encrypt 短期 IP 证书，由 Caddy 自动续期。巡检在剩余不足 2 天时失败。查看 Caddy 日志，并确认公网 80 的 `/.well-known/acme-challenge/` 仍转发到 Caddy。
