---
name: daily-stability-and-sre
description: 执行生产系统日常稳定性维护、端到端业务探针巡检、真实可观测指标治理、Prometheus 告警单测、线上突发故障五步应急止血、系统化根因定位（Systematic Debugging）与无指责复盘时使用；触发词包括稳定性维护、值班、告警、SLO、故障止血、线上排障、复盘、Postmortem、业务探针。不适用于账实不符长短款冲正（请转交 reconciliation-and-fund-safety）或代码发布前门禁总评审（请转交 process-review-and-delivery-gate）。
---

# 日常稳定性维护、真实可观测与故障复盘 Skill

> **铁律（Iron Law）**：`/actuator/health = UP` 只证明进程活着，**绝不等于业务链路正常**；指标缺数严禁伪装成 0 或成功；线上故障永远**先定界止血、保留现场，再做系统化根因定位**；复盘整改必须沉淀为代码/告警/脚本门禁，拒绝口头“下次注意”。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 7×24 核心系统的日常巡检、SLO/告警规则演进与可观测大盘防盲区建设；
  - 线上告警响起、用户报障延迟/报错、队列积压、服务降级或突发 P0/P1 故障应急止血；
  - 事后无指责故障复盘（Postmortem）、故障注入演练（仅限隔离 `lab` 环境）与防复发门禁沉淀。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 聚焦长短款对账定界、冻结与反向凭证冲正 → 转交 `reconciliation-and-fund-safety`；
  - 聚焦发布前全套构建、测试、制品与流程合规总评审 → 转交 `process-review-and-delivery-gate`；
  - 聚焦配置灰度策略与单节点漂移治理 → 转交 `config-distribution-and-rollout`。

## 2. 强制红线与不变量

1. **进程存活 ≠ 业务闭环**：日常与发布后巡检必须包含端到端业务链路探针（如 Topic 完整、Outbox 收敛、核心交易/查询闭环），禁止只看 HTTP 200 `/health`。
2. **诚实观测（Honest Observability）**：监控查询超时、无样本或 `NaN` 必须显式标为缺数/未知，禁止填默认 0 制造“全绿假象”；业务计数仅在事务 `afterCommit` 上报。
3. **止血优先、现场优先、事实与猜测严格分离**：重启/切流前先抓线程栈、错误日志、GC 与关键表快照；复盘报告硬划分「已核实事实 / 推断假设 / 未知项」。
4. **单机多项目隔离铁律**：线上维护与发布只操作目标应用容器与平滑重载代理，严禁顺手重启数据库、消息队列或同机其他运行服务。
5. **故障注入隔离 + 三振升级**：故障注入严格锁死在 `lab` Profile；线上定位按「证据采集 → 模式对比 → 单一假设验证」推进，连续 3 次局部假设落空立刻升级架构/多方联调会诊。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：日常防盲区巡检与告警代码化单测
1. 核验 `/actuator/health`、`/deployment.json`（核对前后端 Commit 与 `status: verified`）、关键 Topic 完整性与端到端合成探针；
2. 巡检黄金指标：QPS、p95/p99、错误率、JVM Heap/GC、Hikari 连接池活跃比、Kafka Lag、Outbox Backlog、未闭环对账差异与磁盘/Swap 水位；
3. 每次改动告警规则必须实跑仓库告警单测与公共探针：
   ```bash
   ./scripts/verify-public-alerts.sh
   ./scripts/verify-governance.sh
   ```

### Phase 2：线上突发故障五步应急响应（MTTR 最小化）
1. **3 分钟定界影响面**：是否伤及资金正确性？波及哪些接口/标的/用户？最近 24 小时有无发布、配置或上游变更？
2. **5 分钟可控止血**：优先执行最近变更一键回退、开启限流/熔断开关、按标的/渠道隔离或冻结高危资金出口；
3. **保留第一现场**：切流或重启前保留容器日志、线程/堆转储与关键数据库状态，绝不盲目重启销毁线索；
4. **系统化根因定位（Systematic Debugging）**：追溯第一错误源头 → 对比正常/异常基线 → 提出单一可证伪假设并验证（禁止同时改五个参数碰运气）；
5. **收敛核验与透明同步**：积压追平、对账差异清零、核心指标回归基线后才解除告警，期间按固定节拍向业务/客服/管理层同步事实进展。

### Phase 3：无指责复盘与防复发门禁固化
复盘文档必须齐备 6 项硬要素：
1. 客观事故摘要与量化影响面（不粉饰）；
2. 精确时间线（发生 → 发现 → 止血 → 恢复，量化 MTTD / MTTR）；
3. 根因分析（直接原因 + 系统/流程深层原因，事实与推断分栏）；
4. 现有监控与发布门禁为何未提前拦截；
5. 绑定责任人、截止日期与**代码/脚本级交付物**的整改项（新告警单测、新 CI 回归测试、新发布检查）；
6. 沉淀为对应领域 Skill 反例条目，防止换人踩同一个坑。

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “`/actuator/health` 已经返回 UP 了，服务恢复正常，可以关单下班” | 拒绝。Kafka Topic 缺失、Outbox 停滞或下游拒写时 `/health` 照样是 UP；必须核验业务闭环探针与 Lag 收敛。 |
| “先重启一下服务看看能不能好，日志回头再找” | 拒绝。盲目重启会销毁现场线程栈与连接池状态，导致幽灵故障反复复发；先采证、先判断是否可安全回退。 |
| “这次是值班同学手滑，复盘写个‘下次操作仔细点’就行了” | 拒绝。人的失误永远是系统防护不足的结果；必须落地自动化脚本防呆、前置校验或双人审批门禁。 |
| “告警规则改个阈值很简单，直接上线就行，不用跑 `promtool` 单测” | 拒绝。阈值单位错位或 PromQL 标签写错会导致关键告警永久哑火；必须通过 `alerts.test.yml` 单元测试。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS`（健康/已收敛） | `BLOCK`（风险未闭环/存在告警盲区） | `NEEDS_HUMAN_DECISION`（需升级止血或决策切流）
- `INCIDENT_OR_PATROL_REPORT`: 影响面 / MTTD-MTTR / 已核实事实 vs 推断 vs 未知项 / 固化门禁清单
- **上下游交接**：
  - 上游发布门禁校验 ← `process-review-and-delivery-gate`
  - 涉及资金差异冻结与冲正 → `reconciliation-and-fund-safety`
  - 涉及配置误变更与回退 → `config-distribution-and-rollout`
  - 涉及性能容量瓶颈根治 → `high-concurrency-performance`

## 6. 仓库可执行门禁与实证锚点

- 告警与探针：`infra/prometheus/alerts.yml`、`infra/prometheus/alerts.test.yml`、`scripts/verify-public-alerts.sh`、`scripts/verify-public-funds-chain.sh`
- 复盘与治理台账：`docs/postmortems/`、`docs/management/10-slo-disaster-recovery.md`、`governance/`（5 份机器台账 + `scripts/verify-governance.sh`）
- 线上实证页面：<https://124.223.164.254/#postmortem>、<https://124.223.164.254/#demo>

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所 7×24 稳定性体系与真实可观测建设）**：搭建覆盖核心交易、清结算、Kafka/Outbox 与数据库水位的 SLO 与真实可观测体系；落地 Prometheus 告警代码化单元测试、端到端合成业务探针与发布前后同机他服完整性保护（任一非目标容器波动即自动回退），堵住“健康绿灯但业务断流”的经典盲区`[确认槽位：系统年度可用性目标如 99.95%+ 与值班体量]`。
- **场景 B（跨行业迁移——电商大促护航 / 互联网核心在线服务 SRE）**：将“3 分钟定界 + 5 分钟止血 + 保留现场 + 复盘门禁代码化”的 SRE 体系直接复用于电商双十一级大促值守、支付网关稳定性保障与高流量互联网服务日常运维`[确认槽位：大促/关键活动零故障护航次数]`。
- **场景 C（技术负责人 / Tech Lead 视角——无指责复盘文化与演练常态化）**：推动建立“对事不对人”的根因复盘机制与 `lab` 隔离故障演练（模拟网络抖动、消费者重复投递、旧 Epoch 脑裂），强制每条复盘结论转化为可自动执行的 CI 门禁或告警单测，持续拉低团队重复故障率与平均恢复时间（MTTR）`[确认槽位：MTTR 改善幅度与团队值班减负成效]`。
