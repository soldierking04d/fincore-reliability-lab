---
name: trading-execution-lifecycle
description: 设计、改造或审查交易全链路（用户资格/KYC、行情新鲜度与价格笼子、盘前风控额度锁、有界准入与撤单保留通道、单交易对撮合、自成交保护及成交异步交割）时使用；触发词包括撮合、盘前风控、行情保护、撤单竞态、交易状态机。不适用于纯订单幂等与三桶预占实现（请转交 order-creation-and-idempotency）或资金对账冲正（请转交 reconciliation-and-fund-safety）。
---

# 交易全链路、盘前风控与撮合状态机 Skill

> **铁律（Iron Law）**：风控资格未知、行情过期或参考价缺失时必须**失败关闭（Fail-Closed）**拒绝下单；单交易对必须严格保持**单写者顺序（Single-Writer）**；极端波动下必须保证**撤单通道不被下单洪峰饿死**。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 变更用户交易资格校验（账户状态 / KYC / 交易权限）与盘前风控策略；
  - 接入或改造参考行情快照、价格笼子（Price Band）与极端波动保护；
  - 调整撮合核心、单交易对分片（Lane）、自成交保护（STP）或成交/撤单竞态裁决；
  - 改造权威成交事件经 Outbox / Kafka 推送到清结算与行情广播的异步链路。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 聚焦下单幂等键冲突、资金/库存三桶预占与事务提交指标 → 转交 `order-creation-and-idempotency`；
  - 聚焦提币/充币链上通讯与签名机交互 → 转交 `wallet-and-custody-integration`；
  - 聚焦撮合索引扫描优化、内存订单簿算法与微基准压测 → 转交 `high-concurrency-performance`。

## 2. 强制红线与不变量

1. **五条通道物理职责分离**：盘前准入同步返回；高频行情独立摄入且只允许单调更新时间；撮合只处理已批准订单命令；交割走 Outbox + Kafka 异步推进；对账与监控从权威事实反向核对。
2. **盘前失败关闭（Fail-Closed）**：KYC 未通过、权限缺失、行情超期（如 >30s）或价格偏离笼子时，持久化可解释拒绝决定（如 `KYC_NOT_VERIFIED` / `STALE_MARKET_DATA`），不生成撮合单。
3. **单交易对保序与价格时间优先**：跨交易对并行分片，单交易对唯一写入序，严格执行价格优先、同价 FIFO；严禁在撮合热路径外散乱修改订单成交态。
4. **撤单优先留量保护**：下单与撤单共享 Lane 时必须预留独立撤单准入容量（`cancelQueuePerLane`），确保剧烈插针行情下用户和做市商能优先撤单止损。
5. **权威成交不可变**：`trade_execution` 与 `trade_sequence` 一旦落库即成历史权威事实，严禁事后原地篡改。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：审查盘前四重阻断关卡
1. **身份与资格**：校验 `ACTIVE + VERIFIED`，失败直接落审计拒绝，不触碰撮合队列；
2. **行情新鲜度与单调性**：拒绝时间戳倒退覆盖与超期行情；无保护市价单和超价格笼子限价单直接截断；
3. **用户风控行锁**：对用户风险档案加行锁（`FOR UPDATE`），堵死并发下单穿透单笔/日累计限额的窗口；
4. **归属与可用余额**：核验账户归属、币种匹配与 `availableBalance()`，审批与下单写库在同一事务内原子提交。

### Phase 2：核验有界准入与单写者撮合
- 核对按 `symbol` 固定路由到单一 Lane，队列打满立刻返回 `429`（拒绝无界排队与 OOM）；
- 确认入口 `lockSymbol` 仅加锁一次，严禁嵌套方法重复加锁放大持锁耗时；
- 核验部分成交、全部成交、无对手盘撤余与自成交保护（如 `CANCEL_TAKER`）全分支单测覆盖。

### Phase 3：验证撤单/成交竞态与资金释放顺序
- 成交与撤单并发到达时，按单交易对序列化顺序唯一裁决：已成交部分不可撤，仅释放未成交剩余预占；
- 未知订单撤单显式抛错，绝不静默返回成功；
- 仅在权威订单终态提交后释放剩余预占，禁止先放钱再改状态。

### Phase 4：核验下游解耦与实跑回归门禁
- 确认深度/行情广播在撮合关键写路径之外，慢订阅背压不得反压撮合线程；
- 在仓库执行核心交易全生命周期与撮合优化回归测试：
  ```bash
  ./mvnw -B test -Dtest=TradingLifecycleIntegrationTest,MatchingServiceOptimizationTest,SpotFundsServiceTest
  ```

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “行情偶尔延迟几秒，先拿上次缓存价放行，免得影响成交量” | 拒绝。陈旧行情放行市价单会直接引发穿仓/恶意套利；超阈值必须按标的隔离 Fail-Closed。 |
| “下单和撤单放同一个 FIFO 队列实现更简单” | 拒绝。极端行情下单洪峰会把队列打满，导致用户和做市商无法撤单止损；必须强制独立撤单预留配额。 |
| “风控额度校验用 Redis 原子减就够了，不用加 DB 行锁” | 拒绝。Redis 主从切换或过期会导致额度穿透；涉及资金与合规限额必须以数据库行锁或权威状态机兜底。 |
| “只改了自成交逻辑，不用测撤单和成交并发” | 拒绝。自成交保护直接影响对手盘状态和买单价差退回；必须跑通全量撮合与资金闭环测试。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `INVARIANT_CHECK`: 盘前四关 / 单写者锁序 / 撤单预留 / 权威成交不可变 / Outbox 解耦逐项状态
- `FRESH_EVIDENCE`: 实跑测试命令与精确结果（通过/失败/跳过数）
- **上下游交接**：
  - 上游需求契约 ← `requirement-intake-and-contract`
  - 下游订单幂等与三桶资金预占 → `order-creation-and-idempotency`
  - 下游成交后交割对账 → `reconciliation-and-fund-safety`
  - 下游撮合延迟与热点治理 → `high-concurrency-performance`

## 6. 仓库可执行门禁与实证锚点

- 核心实现：`src/main/java/dev/fincore/application/TradingLifecycleService.java`、`MatchingService.java`、`SpotFundsService.java`
- 架构与 16 域说明：`docs/resilient-system-architecture.md`、`docs/exchange-full-lifecycle.md`
- 自动化回归：`TradingLifecycleIntegrationTest`、`MatchingServiceOptimizationTest`、`SpotFundsServiceTest`
- 线上 34 步实时演示：<https://124.223.164.254/#exchange-system-live>

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所撮合与盘前风控深水区）**：设计并维护现货/交易核心链路的五通道解耦架构（同步风控准入、独立行情快照、单标的顺序撮合、Outbox 异步交割、权威反向对账）；在极端行情插针与洪峰压境时，依靠有界准入 `429`、按标的熔断隔离和独立撤单预留队列，保住核心撮合延迟可控与用户止损撤单通道畅通`[确认槽位：覆盖交易品种、峰值下单/撤单 QPS]`。
- **场景 B（跨行业迁移——电商大促 / 金融交易状态机）**：将“单标的顺序裁决 + 失败关闭风控 + 读路径与写路径背压隔离”思想直接平移到电商高并发抢购、票务/酒店库存锁位及互联网金融申购赎回系统，解决高并发下超卖、状态倒退与慢下游拖垮核心交易链路问题`[确认槽位：对应电商/互联网交易场景]`。
- **场景 C（技术负责人 / Tech Lead 视角——风险隔离与架构演进）**：推动把“交易对配置参数、风控开关、行情容错阈值”从硬编码抽离为分级治理体系，建立新业务接入前的强制压测与盘前风控演练准入制，使团队在高频迭代新功能时守住零风控穿透底线`[确认槽位：负责模块边界与团队协同范围]`。
