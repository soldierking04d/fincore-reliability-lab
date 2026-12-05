---
name: order-creation-and-idempotency
description: 实现或审查下单接口、全局幂等防重、资金三桶预占（available/reserved/pending_debit）、库存锁定、多账户确定性加锁、Transactional Outbox 及超时 503 未知态收敛时使用；触发词包括生成订单、幂等键、防重、防超卖、双花、预占扣减、死锁。不适用于撮合排序与行情笼子（请转交 trading-execution-lifecycle）或事后账务冲正对账（请转交 reconciliation-and-fund-safety）。
---

# 订单生成、幂等防重与资金/库存预占 Skill

> **铁律（Iron Law）**：数据库唯一约束是防重的最后防线（Redis 锁不是）；同幂等键不同载荷必须返回 `409` 拒绝而非返回旧单；网络超时/HTTP 503 是「结果未知」而非「确定失败」，上游必须按原幂等键只读查单，**严禁换新单号盲目重试**。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 开发或评审交易下单、电商普通/秒杀下单、支付扣款单或提现指令创建接口；
  - 变更资金三桶状态（`available / reserved / pending_debit`）或电商库存三桶（可售 / 预占 / 已扣）；
  - 处理客户端弱网重试、网关 503 超时、MQ 重复投递、多账户并发死锁或事务回滚指标污染。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 涉及盘前 KYC、行情新鲜度与撮合深度 → 转交 `trading-execution-lifecycle`；
  - 涉及提币打款到链上钱包与确认数回滚 → 转交 `wallet-and-custody-integration`；
  - 涉及高并发热点账户/SKU 锁拆分与索引执行计划优化 → 转交 `high-concurrency-performance`。

## 2. 强制红线与不变量

1. **DB 唯一约束不可替代**：`(user_id, client_order_id)` 或 `business_key` 的数据库唯一索引必须保留，严禁只依赖 Redis `SETNX` 或 JVM 内存 Map 做幂等。
2. **同键异参严禁静默复用**：命中幂等键后必须核对核心载荷（标的/商品、方向、单价、数量/金额），任一字段不符即抛 `409 Conflict`。
3. **单一事务原子闭环**：写订单、预占余额/库存、写状态审计、写幂等记录与写 `outbox_event` 必须在同一 `@Transactional(rollbackFor = Exception.class)` 内提交。
4. **多账户确定性 UUID 升序加锁**：凡涉及两个及以上账户行锁，必须按 `UuidOrder` 严格升序加锁，从根源消灭 AB-BA 循环等待死锁。
5. **指标与副作用严禁在未提交事务内生效**：监控计数走 `afterCommit` 回调，外部通知走 Outbox 异步投递，确保事务回滚零残留、零假指标。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：入口强校验与幂等载荷比对
- 在触库前拦截负数/零金额、超精度小数、非法枚举与空必填字段；
- 进入事务后优先查询 `(user_id, client_order_id)`：
  - 存在且载荷完全一致 → 返回原回执并显式标记 `duplicate=true`；
  - 存在但载荷冲突 → 抛 `BusinessConflictException`（409），绝不覆盖原订单或触发二次扣款。

### Phase 2：三桶模型原子预占与条件更新
- **资金侧**：校验 `availableBalance() >= required`，原子扣减 `available`、等额增加 `reserved`；买单限价与实际成交价产生价差时，在成交转在途阶段立即将多余预占退回 `available`；
- **库存侧**：采用 `UPDATE stock SET available = available - ?, reserved = reserved + ? WHERE sku_id = ? AND available >= ?`，强制校验影响行数 `== 1`，非 1 立即抛错回滚；
- **多账户加锁**：调用前先经 `UuidOrder` 排序去重，再执行 `FOR UPDATE`。

### Phase 3：单调序列、Outbox 与提交后观测
- 使用数据库单调序列分配订单序号，避免分布式时钟回拨造成排序紊乱；
- 同事务写入 `outbox_event` 并提交，由独立 Publisher 投递 Kafka，消费端凭 `inbox_event` 唯一键去重；
- 业务成功计数严格通过 `TransactionMetrics.incrementAfterCommit(...)` 上报。

### Phase 4：终态收敛与可执行回归验证
- 仅在合法终态（`CANCELED / EXPIRED / FILLED`）释放剩余未用预占，释放额绝不超过当前 `reserved` 剩余值；`SUCCESS / FILLED` 为不可逆终态；
- 运行核心资金预占与边界回归门禁：
  ```bash
  ./mvnw -B test -Dtest=SpotFundsServiceTest,FinancialBoundarySafetyTest,TransactionMetricsTest
  ```

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “前端已经做了按钮防连点，后端不用建唯一索引” | 拒绝。弱网重传、网关重试、脚本并发都会绕过前端；数据库唯一约束不可省。 |
| “先扣款提交，再同步发 Kafka，失败了记录个日志人工补” | 拒绝。进程崩溃或网络抖动会导致“扣款成功但履约丢失”的永久挂单；必须同事务落 Outbox。 |
| “超时 503 说明没下单成功，客户端直接生成新单号重发吧” | 拒绝。服务端可能刚好提交成功，换新单号重发会制造真实双花/双单；必须按原幂等键只读查单收敛。 |
| “金额就是前端展示用的，中间算一下用 `double` 转回来没事” | 拒绝。二进制浮点精度漂移会产生 `0.00000001` 对账尾差；全链路零 `float/double`（P3C-PMD 强制拦截）。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `IDEMPOTENCY_AND_LOCK_AUDIT`: 唯一约束名 / 同键异参行为 / 锁序规则 / Outbox 同事务核验 / `afterCommit` 指标核验
- `FRESH_EVIDENCE`: 单元与容器测试实跑输出摘要
- **上下游交接**：
  - 上游需求契约 ← `requirement-intake-and-contract`
  - 下游交易撮合或交割 → `trading-execution-lifecycle`
  - 下游热点账户锁拆分优化 → `high-concurrency-performance`
  - 下游代码与交付审查 → `code-quality-and-refactoring` / `process-review-and-delivery-gate`

## 6. 仓库可执行门禁与实证锚点

- 核心代码：`src/main/java/dev/fincore/application/SpotFundsService.java`、`SettlementService.java`、`TransactionMetrics.java`
- 回归测试：`SpotFundsServiceTest`、`FinancialBoundarySafetyTest`、`TransactionMetricsTest`
- 架构专题与在线实操：`docs/spot-funds-closure.md`、`docs/transaction-boundaries-playbook.md`、<https://124.223.164.254/#fund-safety-lab>

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所订单与三桶资金闭环）**：在交易所订单系统中落地「`(user_id, client_order_id)` 唯一约束 + 同键异参 409 拒绝 + `available / reserved / pending_debit` 三桶预占 + 买单价差实时退回 + Outbox 异步交割」，保证在网关超时、消费者重平衡与节点崩溃注入下 100% 零双花、零负可用余额`[确认槽位：日均订单规模与核心业务线]`。
- **场景 B（电商 / 支付 / 互联网核心链路无缝迁移）**：订单幂等与资金三桶模型和电商“可售/预占/已扣”库存模型完全同构；面对大促秒杀、优惠券核销与支付网关 503 重试，直接复用同款 DB 条件更新（`WHERE available >= ?`）+ 查单收敛状态机 + `UuidOrder` 防死锁，彻底消除超卖与重复扣款`[确认槽位：电商/互联网下单峰值场景]`。
- **场景 C（技术负责人 / Tech Lead 视角——统一基础底座）**：将幂等校验、确定性锁序、Outbox 封装与 `afterCommit` 指标沉淀为团队共享 SDK/代码规约与静态检查门禁，使新同学开发新订单类型时默认继承资金安全边界，不再靠人肉 CR 碰运气`[确认槽位：底座覆盖服务数量]`。
