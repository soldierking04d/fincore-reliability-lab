---
name: reconciliation-and-fund-safety
description: 设计或排障实时/T+1 资金对账、账实不符异常定界（投影异常 vs 实质资损）、差异冻结工单、不可变复式记账、反向凭证冲正及只读 AI 辅助排障边界时使用；触发词包括对账、长短款、错账、冲正、补偿单、平账、复式记账、资金安全。不适用于钱包链上扫块与提币广播（请转交 wallet-and-custody-integration）或线上通用告警/发布巡检（请转交 daily-stability-and-sre）。
---

# 权威对账、异常定界冻结与反向冲正 Skill

> **铁律（Iron Law）**：`ledger_entry` 只能追加禁止 `UPDATE/DELETE`；发现实质资金差异必须默认 `FROZEN_FOR_REVIEW` 冻结待人工复核，**绝对禁止后台任务、脚本或 AI 静默修改余额平账**；AI 在对账中永远只有只读取证与起草凭证草稿的权限。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 开发或改造内部账本对账、T+1 三方支付/渠道对账、交易所资产负债核对任务；
  - 线上触发长短款、账实不符、投影视图缺数/幽灵记录或清结算差异告警；
  - 执行反向凭证冲正（Compensation）、异常冻结工单或建设只读 AI 辅助对账排障副驾。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 涉及提币卡单、链重组（Reorg）与钱包 RPC 通讯 → 转交 `wallet-and-custody-integration`；
  - 涉及下单预占逻辑与幂等防重改造 → 转交 `order-creation-and-idempotency`；
  - 涉及告警规则单测、发布护航与通用故障复盘 → 转交 `daily-stability-and-sre`。

## 2. 强制红线与不变量

1. **不可变复式记账**：所有资金变动以追加分录落库，每笔账务事务强制满足 `SUM(debit) == SUM(credit)`，历史分录零篡改。
2. **差异默认冻结（Freeze-By-Default）**：未查明根因并获得人工签批前，任何实质差异必须进入 `FROZEN_FOR_REVIEW`，阻断自动放行或静默修数。
3. **权威事实与派生投影严格分层**：权威账本/成交为唯一裁决基准；可自动修复的仅限只读派生查询视图（Projection），严禁借“重建投影”修改权威账本。
4. **冲正严守可用余额与同账户合并边界**：反向冲正校验 `availableBalance()`（扣除 `reserved_balance` 与 `pending_debit`）；当收款户与手续费户为同一账户时必须合并校验 `amount + fee`，绝不穿透现货挂单预占。
5. **AI 权限铁笼（Read-Only + Policy Guard）**：AI Agent 仅持 `SELECT` 权限与确定性算术引擎，禁止直连写库、禁止绕过 Kafka Worker Fencing、禁止替人工签批资金指令。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：锁定共同切面与四层核对基准
- 对齐对账切面（Cut-off Time / Batch Window），隔离切日窗口内合法在途单，避免假长短款告警风暴；
- 建立四层核对关系：「不可变权威账本 ↔ 账户余额三桶 ↔ 派生查询投影 ↔ 外部渠道/链上回单」。

### Phase 2：跨表只读取证与确定性复算
- 围绕异常订单或账户只读串联 `order`、`trade_execution`、`ledger_entry`、`outbox_event`、`inbox_event`、`worker_lease` 六张表；
- 使用 `BigDecimal` / 整数代码确定性复算借贷净额、预占差额与 Worker Epoch 轨迹（**严禁让大模型靠心算做加减乘除**）。

### Phase 3：五类异常精准定界（禁止模糊归因）
每条差异必须归入且仅归入以下五类之一：
1. `PROJECTION_ONLY`（仅派生视图缺数或存在幽灵记录，权威账本完好）→ 幂等重建投影并隔离幽灵记录；
2. `CONTAINED_BY_FENCING`（旧 Epoch 拒写或重复投递已被 Inbox 拦下，零资损）→ 附完整证据只读归档；
3. `ASYNC_DELIVERY_STALLED`（源端已提交、Outbox/Kafka 积压未达下游）→ 阻断人工盲重试，恢复通道自动追平；
4. `AUTHORITATIVE_FUND_MISMATCH`（实质资金差异）→ 立即冻结 `FROZEN_FOR_REVIEW`，生成借贷平衡反向凭证草稿交人工双审；
5. `INSUFFICIENT_EVIDENCE_HOLD`（外部回单未回或规则过期）→ 保持挂起并显式标明 `UNKNOWN`，禁止猜测平账。

### Phase 4：反向冲正、闭环复验与可执行门禁
- 人工核对原始凭证签批后，创建独立补偿单按 `UuidOrder` 锁序落库平衡反向分录，并复跑对账核验差异归零；
- 实跑仓库资金与对账回归门禁：
  ```bash
  ./mvnw -B test -Dtest=CompensationServiceTest,FinancialBoundarySafetyTest
  node --test scripts/performance/settlement-database-audit.test.mjs
  ```

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “半夜只差几分钱，我先连库把余额 `UPDATE` 平了明天再查” | 拒绝。直接改余额会永久破坏财务审计链并掩盖系统性并发 Bug；必须冻结并走反向凭证。 |
| “冲正时看用户总余额 `balance` 够扣就行了” | 拒绝。忽略 `reserved_balance` 会把用户挂单预占的钱扣穿，引发交割穿仓；必须按 `availableBalance()` 校验。 |
| “让 AI Agent 查出差额后顺手把平账接口调了，省得值班起床” | 拒绝。AI 出现幻觉或误定界会直接造成真金白银损失；AI 只能只读取证与起草草稿，签批权 100% 归人工。 |
| “两笔账借贷总额碰巧能对上，应该没问题” | 拒绝。错误分录互相抵消会制造假平衡；必须逐笔校验三联分录、业务单头与 Inbox/Outbox 唯一性。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `TRIAGE_CLASS`: 上述 5 类定界枚举之一 + 影响账户/金额明细（精确整数/BigDecimal）
- `EVIDENCE_PACKET`: 跨表只读证据链、确定性复算结果、未知项清单及（如需）借贷平衡反向凭证草稿
- **上下游交接**：
  - 上游成交与订单事实 ← `trading-execution-lifecycle` / `order-creation-and-idempotency`
  - 涉及链上或钱包托管差异 → `wallet-and-custody-integration`
  - 事后缺陷沉淀与防复发复盘 → `daily-stability-and-sre`

## 6. 仓库可执行门禁与实证锚点

- 核心实现：`src/main/java/dev/fincore/application/CompensationService.java`、`ReconciliationService.java`、`TradeReliabilityService.java`
- 回归测试：`CompensationServiceTest`、`FinancialBoundarySafetyTest`、`scripts/performance/settlement-database-audit.test.mjs`
- 旗舰线上交互工作台：<https://124.223.164.254/#ai-recon-triage>（5 大典型异常定界 + 策略围栏红队拦截 + 审计包导出）

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所实时与 T+1 权威对账闭环）**：构建覆盖“订单 ↔ 成交 ↔ 不可变复式账本 ↔ 余额三桶 ↔ 外部渠道/链上”的多层对账体系；将排障痛点从“人工翻六张表半小时定不了界”升级为“只读跨表取证 + 确定性复算 + 五类精准定界 + 差异默认冻结 + 借贷平衡反向凭证草稿”，在保障零静默改数前提下大幅缩短异常定界 MTTR`[确认槽位：日均核对笔数与历史零资损记录]`。
- **场景 B（跨行业迁移——三方支付 / 电商清结算 / 金融账务）**：同一套“权威事实 vs 派生投影分层 + 共同切面防假差异 + 反向冲正严守可用余额”框架，可直接落地于电商平台商家结算对账、跨境支付通道长短款核销与互联网金融清算系统`[确认槽位：支付或电商账务协同经历]`。
- **场景 C（技术负责人 / Tech Lead 视角——AI 赋能资金排障的安全边界）**：主导 AI 辅助排障落地时，坚持“先立权限围栏（Read-Only + Policy Guard + 无写库通道），再谈提效”，用工程化红线说服业务、风控与合规审计团队放心接入 AI 副驾，形成可审计的金融级 AI 治理样板`[确认槽位：跨财务/风控/审计协作经验]`。
