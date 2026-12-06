# FinCore 工程实战 Skill 集合（10 大高技术含量研发与运维维度）

本目录是 **[企业级 AI 全链路落地体系（7 阶段蓝图）](../docs/enterprise-ai-operating-system.md)** 的 **第 1 阶段资产底座（Skill 层）**——在完整的企业级 AI 工程闭环中，Skill 负责将一线交易、资金安全、高并发 QPS、线上事故 SRE 与交付规范固化为版本化 `SKILL.md`，并向上对接 **Multi-Agent 分权 → 确定性 Workflow → Delivery 交付闸门 → 只读 AI 排障 → 业务巡检与合规审计 → Kill Switch 长期守护**。

本集合融合了金融级强一致红线（[AGENTS.md](../AGENTS.md)）与业界主流 Agent Skill 工程范式（`agentskills.io` 精准触发与负向排除规范、`obra/superpowers` 铁律/反合理化/双阶段评审/完成前新鲜校验、`trailofbits/skills` 变体扫描），兼容 Antigravity、Codex、Claude Code、Gemini 等主流 Agent 平台。

---

## 一、10 大核心 Skill 总览（按技术壁垒与关注度排序）

> 排序优先级：**AI 工程与交付闸门 → 资金安全与权威对账 → 高并发 QPS 性能优化 → 线上事故应急与 SRE 复盘 → 交易所撮合与钱包通讯 → 订单幂等、配置分发与需求契约**。

| 推荐序 | Skill 目录 | 覆盖维度 | 核心铁律（Iron Law）与解决痛点 | 适用行业赛道 |
| --- | --- | --- | --- | --- |
| `01` | [process-review-and-delivery-gate](process-review-and-delivery-gate/SKILL.md) | **AI 流程评审 & 交付闸门** | 无新鲜实跑证据禁止宣称完成（5 步闸门）；三振止损；制品 Commit/SHA-256 绑定与安全发布 | 全生命周期 AI 辅助研发治理 |
| `02` | [code-quality-and-refactoring](code-quality-and-refactoring/SKILL.md) | **两阶段 CR & 安全重构** | 先写失败 TDD 测试；两阶段独立 CR（先规范后质量）+ 变体扫描 + 五步反奉承响应 | 所有强研发核心工程团队 |
| `03` | [reconciliation-and-fund-safety](reconciliation-and-fund-safety/SKILL.md) | **资金安全 & 权威对账** | 账本只增不改；差异默认冻结严禁静默平账；AI 仅只读取证与起草平衡反向凭证 | 交易所 · 银行/支付 · 电商账务 |
| `04` | [high-concurrency-performance](high-concurrency-performance/SKILL.md) | **高并发 QPS & 热点优化** | 先证结果 100% 等价再谈提速；禁止 HTTP 202 冒充吞吐；真实 `EXPLAIN`/JFR 定位热点行锁 | 交易所 · 电商大促 · 互联网核心 |
| `05` | [daily-stability-and-sre](daily-stability-and-sre/SKILL.md) | **事故应急 & 7×24 SRE** | `/health=UP` ≠ 业务正常；缺数不伪装 0；先止血保留现场再系统定位，复盘代码化 | 7×24 核心线上系统 |
| `06` | [trading-execution-lifecycle](trading-execution-lifecycle/SKILL.md) | **交易撮合 & 盘前风控** | 资格/行情异常 Fail-Closed；单交易对保序；撤单保留通道绝不被下单洪峰饿死 | 交易所 · 交易核心系统 |
| `07` | [wallet-and-custody-integration](wallet-and-custody-integration/SKILL.md) | **钱包通讯 & 签名隔离** | 业务层零私钥；先冻后提终态才解冻；RPC 超时挂起查单防链上不可逆双花与 Reorg | 数字资产交易所 · 跨境支付托管 |
| `08` | [order-creation-and-idempotency](order-creation-and-idempotency/SKILL.md) | **订单幂等 & 三桶预占** | DB 唯一约束防重；同键异参 409 拒绝；503 超时查单不重发；三桶预占与 UUID 锁序 | 交易所 · 电商 · 互联网 · 支付 |
| `09` | [config-distribution-and-rollout](config-distribution-and-rollout/SKILL.md) | **配置分发 & 秒级回退** | Validate-Before-Apply；断网/空配置本地 LKG 兜底；高危配置灰度与单文件 inode 保护 | 交易所 · 电商 · 互联网 · 金融 |
| `10` | [requirement-intake-and-contract](requirement-intake-and-contract/SKILL.md) | **接需求 & 测试合同** | 缺「非目标 / 五类异常 / 待决决策」一律阻断；杜绝脑补口径与需求变更漏测 | 交易所 · 电商 · 互联网 · 金融 |

---

## 二、跨 Skill 全生命周期交接链路

每个 Skill 都有清晰的**正向触发词、负向排除边界（避免误触发）与标准裁决输出（`VERDICT`）**，按端到端研发交付链路串联：

```mermaid
flowchart LR
  S10["接需求与测试合同"] --> S06["交易全链路与撮合"]
  S10 --> S08["订单幂等与三桶预占"]
  S10 --> S09["配置分发与灰度"]
  S06 --> S08
  S08 --> S03["资金安全与权威对账"]
  S08 --> S07["钱包通讯与签名隔离"]
  S07 --> S03
  S06 --> S04["高并发 QPS 性能优化"]
  S08 --> S04
  S06 --> S02["两阶段 CR 与安全重构"]
  S08 --> S02
  S03 --> S02
  S09 --> S02
  S04 --> S02
  S02 --> S01["AI 流程评审与交付闸门"]
  S09 --> S01
  S01 --> S05["事故应急与 7x24 SRE 复盘"]
  S05 --> S10
```

---

## 三、每个 Skill 的统一工程结构（v2 升级标准）

1. **精准路由 Frontmatter**：明确触发动作关键词 + 显式负向排除边界（告诉 Agent 何时**不要**触发并应转交哪个兄弟 Skill）。
2. **铁律（Iron Law）**：顶部硬阻断红线，防止 Agent 在长上下文中稀释底线。
3. **可执行 SOP + 确定性命令**：绑定仓库真实测试、静态分析、`EXPLAIN`、`promtool` 或发布校验命令，拒绝空泛口号。
4. **反合理化红旗表（Anti-Rationalization）**：提前列举研发与 AI 最常用来偷懒绕过流程的借口，给出直接拦截规则。
5. **标准裁决输出（Verdict & Handoff）**：强制输出 `PASS / BLOCK / NEEDS_HUMAN_DECISION` 与上下游交接路由。
6. **真实一线实战沉淀**：每个 Skill 底部均结合 **全球化数字资产交易所（现货业务后端技术负责人）**、**大型本地生活与电商平台（架构师/技术专家，双十一与多来源订单迁移）**、**分布式云平台（鉴权单机 QPS 3,000+ → 6,000+）** 与 **FinCore 实验室** 的真实项目经验沉淀，无占位符与夸大口径。

---

## 四、Skill 路由准确性评估矩阵（Trigger Eval Matrix）

用于定期压测 Agent 对本集合 10 个 Skill 的路由准确率（防止重叠误触发）：

| 测试输入示例（User Request） | 应当触发（Should Trigger） | 禁止误触发（Should NOT Trigger） |
| --- | --- | --- |
| “代码改完了准备合并上线，帮我按全流程核验是否缺测试、缺门禁、缺发布回退准备” | `process-review-and-delivery-gate` | `requirement-intake-and-contract` |
| “帮我 Review 当前分支相对 main 的代码 Diff，并检查同类 NPE 边界漏洞” | `code-quality-and-refactoring` | `process-review-and-delivery-gate` |
| “线上对账发现多出一笔账务记录，帮我定界是投影问题还是资金差额，并起草冲正方案” | `reconciliation-and-fund-safety` | `daily-stability-and-sre` |
| “PostgreSQL 撮合查询带 LIMIT 1 依然很慢，而且手续费总户高并发锁等待飙升” | `high-concurrency-performance` | `code-quality-and-refactoring` |
| “线上 `/actuator/health` 是 UP 但订单消费积压，怎么 5 分钟内定界止血并写复盘？” | `daily-stability-and-sre` | `reconciliation-and-fund-safety` |
| “极端行情时下单量暴涨导致用户撤单超时，帮我看撮合和队列隔离怎么改” | `trading-execution-lifecycle` | `reconciliation-and-fund-safety` |
| “提币调钱包服务超时了，能不能自动重试？另外卡在链上的单怎么用 RBF 加速？” | `wallet-and-custody-integration` | `order-creation-and-idempotency` |
| “客户端网关 503 重试后产生了两笔扣款订单，怎么改造幂等与预占？” | `order-creation-and-idempotency` | `wallet-and-custody-integration` |
| “交易对风控参数要支持集群热更新，怎么防配置中心抖动下发空配置并支持秒级回退？” | `config-distribution-and-rollout` | `high-concurrency-performance` |
| “产品发来一版大促手续费活动 PRD，但没写超时和退款规则，帮我拆一下任务” | `requirement-intake-and-contract` | `code-quality-and-refactoring` |

---

## 五、关联在线交互实证

- 在线作品集与架构全景：<https://124.223.164.254/>
- AI Agent 辅助对账排障与异常定界：<https://124.223.164.254/#ai-recon-triage>
- 企业级 AI、Skill 门禁实操与集合入口：<https://124.223.164.254/#enterprise-ai>
- 资金安全六道防线与实操对照台：<https://124.223.164.254/#fund-safety-lab>
- 模拟交易所 34 步真实后端沙盒：<https://124.223.164.254/#exchange-system-live>
