---
name: high-concurrency-performance
description: 定位高并发性能瓶颈、治理热点账户或爆款 SKU 行锁竞争、优化 PostgreSQL 执行计划与混合索引方向、瘦身持锁路径、选型内存订单簿或 Top-K 剪枝算法并验证结果 100% 等价时使用；触发词包括性能优化、p99 延迟、慢查询、EXPLAIN、热点行锁、分片、压测、吞吐、GC 调优。不适用于纯功能重构与代码风格审查（请转交 code-quality-and-refactoring）或日常告警巡检与发布止血（请转交 daily-stability-and-sre）。
---

# 高并发热点治理、SQL/索引与低延迟优化 Skill

> **铁律（Iron Law）**：**先证明优化前后输出 100% 等价，再谈提速**；禁止拿入口受理（HTTP 202）冒充端到端吞吐；无真实火焰图/JFR、`EXPLAIN (ANALYZE, BUFFERS)` 或压测基线数据，**禁止拍脑袋盲目优化**。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 核心接口尾延迟（p95 / p99 / p99.9）飙升、连接池打满、数据库 CPU 冲高或 Kafka/Outbox 严重积压；
  - 平台手续费总户、大卖家户、热门交易对或大促爆款 SKU 发生行锁串行化争抢；
  - 执行 SQL 执行计划审计、索引方向改造、持锁热路径减负、数据结构升级或大促前容量摸底压测。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 聚焦代码规范、边界 NPE 修复与 PR 两阶段审查 → 转交 `code-quality-and-refactoring`；
  - 聚焦盘前风控策略与交易状态机规则变更 → 转交 `trading-execution-lifecycle`；
  - 聚焦线上突发雪崩的 5 分钟紧急止血与复盘 → 转交 `daily-stability-and-sre`。

## 2. 强制红线与不变量

1. **正确性等价优先于微秒提速**：任何查询改写、剪枝算法或缓存/分片方案，必须用同一批输入逐条断言最终账务状态、排序结果与回执 100% 一致。
2. **禁止指标造假与入口口径混淆**：容量数据必须拆分「入口准入排队 / 事务执行 / DB 落盘 / 异步端到端收敛」四段，严禁只报 HTTP 202 接收速率或拿未实跑配置参数外推生产容量。
3. **持锁临界区绝对最小化**：持有数据库行锁或交易对锁期间，禁止发外部 RPC、禁止重复查不可变数据、禁止执行高频全表 `COUNT(*)`。
4. **全部并发边界显式受控**：线程池、撮合 Lane 队列、Hikari 连接池、Kafka `max.poll.records` 与 Outbox 批次均须设硬上限并配 `429` 过载保护。
5. **透明标注实测环境与代价权衡**：报告必须标明硬件规格、数据量、预热轮次、均值与 p99/p99.9 分布，并如实说明未测项及写放大/WAL 增量代价。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：证据先行——六段拆解真实瓶颈
优化前先采集真实基线（缺数据即 `BLOCK`）：
1. 入口限流与队列等待耗时；
2. 数据库行锁 / Advisory Lock / 单写者 Lane 锁等待；
3. SQL 真实计划 `EXPLAIN (ANALYZE, BUFFERS)`（盯紧 `Actual Rows`、共享缓冲命中、`Incremental Sort` 与回表）；
4. 单事务内 SQL 往返次数与 WAL 刷盘；
5. JVM JFR CPU / Allocation / GC Pause；
6. Outbox → Kafka → Worker 异步端到端收敛延迟。

### Phase 2：数据库与持锁热路径精准瘦身
- **混合方向索引消除反扫**：对「价格降序、序号升序」等混合排序，建立方向匹配的复合索引把扫描行从数千行压至 1 行（同时评估写放大与存储增量）；
- **削减持锁期冗余 SQL 与重复加锁**：去除嵌套重复 `lockSymbol`；事务内缓存不可变映射（如 `SpotFundsService.capture` 将持锁查询从 `5*N` 降至 `<= N`）；仅当批次打满上限时才统计积压，空闲期零 `COUNT(*)`；
- **热点账户确定性分片**：对平台手续费户/平台汇总户用 `FeeShardRouter` 哈希分片并发入账，再由低频异步归集任务按 `UuidOrder` 汇总至主财资户。

### Phase 3：数据结构剪枝与等价性压测
- **Top-K 检索剪枝**：Block-Max 分块上界剪枝跳过无望进入前 K 的整块文档，先逐条断言排序结果 100% 一致；
- **订单簿/撮合结构对比**：对比列表线性扫描与「价格树 + 同价 FIFO + 订单哈希索引」，按价位密集度与 GC 压力选型，独立预热后汇报吞吐与 p99.9。

### Phase 4：端到端压测 + 全集逐笔验账
```bash
node --test scripts/performance/settlement-comparison.test.mjs scripts/performance/settlement-database-audit.test.mjs
./mvnw -B test -Dtest=MatchingServiceOptimizationTest,SpotFundsServiceTest
```
- 压测结束后必须执行全集逐笔验账：确认零丢单、零重复、借贷平衡、Outbox 100% `PUBLISHED` 且无 OOM。

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “SQL 里写了 `LIMIT 1`，肯定只扫一行，不用跑 `EXPLAIN ANALYZE`” | 拒绝。B-tree 排序方向不匹配时 `LIMIT 1` 也会反扫数千行再增量排序；必须看真实 `EXPLAIN (ANALYZE, BUFFERS)`。 |
| “把同步落库改成先写 Redis 再异步刷库，QPS 立刻翻十倍” | 拒绝。金融与核心库存不能拿 Redis 当最终账本，断电丢账直接 P0；必须靠持锁瘦身、索引匹配与分片在强一致前提下提速。 |
| “单机压测平均响应 5ms，大促肯定没问题” | 拒绝。平均值会掩盖热点账户行锁争抢引发的 p99.9 爆炸与连接池耗尽；必须跑 `hot-payer / shared-fee / sharded-fee` 并发对照。 |
| “只调了批次参数，不用重跑逐笔验账” | 拒绝。批次与并发度改动极易暴露边界锁序与超时积压问题；每次性能变更都必须伴随全集正确性核验。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `BENCHMARK_DELTA`: 优化前后基线对照（环境规格 / 数据量 / QPS / p95 / p99 / `Actual Rows` / 写放大代价）
- `EQUIVALENCE_PROOF`: 等价性与逐笔验账通过记录
- **上下游交接**：
  - 上游热点业务链路 ← `trading-execution-lifecycle` / `order-creation-and-idempotency`
  - 优化代码需过双阶段质量与变体审查 → `code-quality-and-refactoring`
  - 限流/连接池参数调优灰度生效 → `config-distribution-and-rollout`

## 6. 仓库可执行门禁与实证锚点

- 持锁与分片优化实现：`SpotFundsService.java`、`MatchingService.java`、`OutboxPublisher.java`、`FeeAggregationService.java`
- 压测与执行计划审计：`scripts/performance/settlement-comparison.test.mjs`、`settlement-database-audit.test.mjs`
- 线上实测与复跑专题：<https://124.223.164.254/#search-matching-performance>、<https://124.223.164.254/#settlement-optimization>、<https://124.223.164.254/#performance-engineering>

## 7. 实战经验沉淀（Bybit · 阿里巴巴 · 优朋普乐）

- **Bybit｜大行情 P99 治理、手续费热点拆分与 20 万 TPS 链路容量规划**：在极端大行情下明确区分「成交消费积压」与「单笔入账变慢」两类瓶颈，重点治理手续费等热点账户与清结算 P99 尾延迟；参与现货下单/撤单链路容量规划与压测（峰值约 **20 万 TPS**，明确口径为下单/撤单链路而非撮合或清结算），支持按流量动态伸缩并预留持续扩容空间。
- **阿里巴巴本地生活｜百万级并发平台与双十一大促容量保障**：参与百万级并发平台项目（平台项目口径）及双十一保障，按不同订单来源的业务量与流量峰值制定容量预算与全链路压测方案；合理分配负载并预留冗余，避免系统切流与大促洪峰叠加冲击同一入口。
- **优朋普乐科技｜单机 QPS 翻倍重构**：主导分布式云平台鉴权服务性能重构，单机 QPS 从 `3,000+` 提升至 `6,000+` 且资源消耗同步下降，结合 `Prometheus` 与 `JFR` 建立可量化、可对照的性能验收习惯。
