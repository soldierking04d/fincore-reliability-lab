---
name: process-review-and-delivery-gate
description: 执行研发全流程评审（Process Review）、宣称任务完成前的新鲜证据校验（Verification-Before-Completion）、分支收尾/PR 交付检查、CI 制品与生产安全发布前后闸门复核时使用；触发词包括流程评审、交付验收、完成校验、发布前检查、CI 门禁、合规核验、上线前确认。不适用于单点代码语法重构（请转交 code-quality-and-refactoring）或单点需求内容拆解（请转交 requirement-intake-and-contract）。
---

# 流程评审、完成前新鲜证据校验与安全发布闸门 Skill

> **铁律（Iron Law）**：**NO COMPLETION CLAIMS WITHOUT FRESH VERIFICATION EVIDENCE（没有新鲜的、亲眼读过原始输出且退出码为 0 的验证证据，禁止宣称任何任务“已完成 / 已修复 / 测试通过 / 可上线”）。** 任何跳步骤、用历史旧结果充数、或仅凭“应该没问题”推进发布的流程，一律强制 `BLOCK`。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 准备向团队/业务/用户宣称“开发完成”“缺陷已修”“全部测试通过”或“可以合并/上线”之前；
  - 审查一条研发交付链路是否跳过了关键工程环节（需求契约 → TDD → 两阶段 CR → 静态分析 → 容器测试 → 公开合规 → CI 制品 → 安全发布）；
  - 执行分支收尾、PR 提交、版本发布包校验（SHA-256 / Commit 绑定 / 同机隔离快照）与发布后生产复核。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 正在细化 PRD 业务边界 → 转交 `requirement-intake-and-contract`；
  - 正在逐行审查代码 Diff 与并发边界 → 转交 `code-quality-and-refactoring`；
  - 线上已发生故障需立即止血 → 转交 `daily-stability-and-sre`。

## 2. 强制红线与不变量

1. **五步完成闸门（5-Step Gate Function，源自 `superpowers`）**：每次给出完成声明前必须按序完成：**① IDENTIFY**（确定能证明结论的精确命令）→ **② RUN**（在最新代码上**重新运行**完整命令，绝不复述旧日志）→ **③ READ**（读取完整原始输出与精确退出码/跳过数）→ **④ VERIFY**（核对输出确实支撑每一句声明，0 失败 0 跳过）→ **⑤ CLAIM**（附实测命令与结果再作声明）。
2. **全链路环节不可跳步**：涉及核心交易、资金或配置变更的交付必须同时具备：需求不变量说明、失败先行的回归测试、两阶段 CR 结论、零跳过自动化验证与合规门禁通过。
3. **单一真相与原子版本绑定**：CI 构建产物、后端运行镜像、前端静态文件与线上 `/deployment.json` 必须绑定同一 Git Commit，禁止混拼旧产物或手工覆盖半成品。
4. **发布不伤邻且可自动回退**：发布前采集宿主机其他项目容器快照与备份目录；若发布窗口内出现任何非目标容器异常波动或发布后 SHA-256/健康核验不通过，必须自动回退并标为未发布成功。
5. **三振流程止损**：同一交付卡点（如构建、环境依赖或回归测试）连续 3 次修补仍失败，强制中止盲目试错，输出阻塞根因报告升级人工架构决策。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：研发流程完整性审计（Process Audit）
逐项检查当前变更是否越过以下 6 道流程护栏（任一不满足且无书面豁免则 `BLOCK`）：
1. **需求与非目标清晰**：变更范围与 `Out of Scope` 明确，无隐式需求外溢；
2. **金融/安全红线未破**：逐条对照 `AGENTS.md` 13 条铁律，零 `float/double` 算钱、零静默吞异常、零削弱测试、零公开绕过 Kafka Fencing 写口；
3. **两阶段 CR 已闭环**：基于精确 `BASE_SHA..HEAD_SHA` 完成规范合规 + 代码质量/变体审查，零未闭环 `Critical`；
4. **文档与契约清单同步**：测试数、统计文件（如 `project-stats.json`）、制品清单（如 `source-manifest.json`）与代码同步更新，无漂移；
5. **公开内容与脱敏合规**：零内部敏感词、零本机绝对路径泄露、零私钥/Token 入库；
6. **并发/重试/部分失败说明齐备**：变更说明写清并发安全、重试行为与部分失败时的收敛路径。

### Phase 2：本地全套新鲜门禁验证（Fresh Verification Gate）
按变更类型运行对应完整命令（严禁跳过失败或忽略 `Skipped > 0`）：
```bash
# 1. 治理、AI 治理与项目结构校验
./scripts/verify-governance.sh
./scripts/verify-ai-governance.sh
./scripts/verify-code-conventions.sh
java scripts/ValidateProject.java .

# 2. 后端全量测试 + 静态分析（完整验证环境含 PostgreSQL/Kafka 容器）
./mvnw -B test pmd:check spotbugs:check

# 3. 公开内容合规扫描（若涉及站点/文档/Skill 发布）
bash scripts/verify-public-content.sh
```

### Phase 3：分支收尾与生产安全发布护航
- **合并前检查**：确认 `git status` 洁净、无临时垃圾文件/误提交密钥、Commit 粒度清晰且具备独立回退能力；
- **云端 CI → 制品 → 安全发布**：
  1. 等待官方 CI 全 Job 变绿并产出可追溯 Release Bundle（同步复核 `bounded-http-load`、`broker-recovery`、`database-restore`、`kafka-volume-migration` 四类独立恢复与压测证据）；
  2. 通过标准受控发布入口（`verify-release.py prepare --run <RUN_ID>` + `deploy-tencent-cloud.sh`）执行，保留 `/opt/fincore-backups/<release-id>`（含 `preflight.json` 与 `postflight.json`）；
  3. 发布后强制三检：`/actuator/health = UP` + `/deployment.json`（Commit 与 `status: verified`）+ 实际容器 JAR SHA-256 与逐文件 HTTPS 核验 + 核心页面与业务探针通过。

### Phase 4：生成可审计交付放行单（Release Sign-Off Packet）
交付结论必须显式区分：
- **已实测通过项**（附命令、退出码、通过/跳过计数）；
- **本轮未覆盖/待人工确认项**（如仅本地验证未推远端、或某环境受限项）；
- **明确回退路径**（备份 ID / 目标 Commit）。

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “刚才改动前测试全绿了，最后只顺手修了一行注释/配置，不用重跑” | 拒绝。顺手一行的笔误、缺逗号或统计漂移就能打挂 CI 或生产；凡在最后一次测试后动过文件，必须重新执行新鲜验证。 |
| “这个容器测试在我本机环境起不来，跳过它先算通过吧” | 拒绝。`Skipped` 不是 `Passed`；严禁把跳过包装成全绿，必须明确标注未测范围或拉起容器完成真跑。 |
| “我刚刚看代码逻辑绝对没问题，应该/大概/大概率修好了” | 拒绝。出现“应该/大概/看起来没问题”就是红旗警报——说明缺失新鲜实跑证据，立刻执行 Gate Function 拿原始输出。 |
| “为了赶上线，直接 SSH 上生产 `docker compose up` 手工覆盖一下吧” | 拒绝。绕过 CI 与安全发布闸门会破坏版本追踪并可能波及同机其他服务；必须走标准制品包 + 前后隔离快照发布。 |
| “改了 3 次还是报错，我再换第 4 个小补丁试试” | 拒绝。触发三振法则（Three-Strikes），立刻停止盲试，回退审查根因与架构假设。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS_READY_TO_SHIP` | `BLOCK_MISSING_EVIDENCE` | `NEEDS_HUMAN_DECISION`
- `PROCESS_GATE_MATRIX`: 6 道流程护栏逐项状态（`PASS / FAIL / N/A`）
- `FRESH_VERIFICATION_LOG`: 每一条实跑命令 + 精确退出码 + `passed / failed / skipped` 计数
- `ROLLBACK_PLAN`: 回退目标版本或备份标识
- **上下游交接**：
  - 上游全部 9 个领域 Skill 执行完毕后统一汇入本 Skill 做交付前总评审；
  - 发布放行后交由 `daily-stability-and-sre` 接管上线后观察期与 7×24 巡检。

## 6. 仓库可执行门禁与实证锚点

- AI 与研发流程契约：`AGENTS.md`、`ai/developer-adoption/common-workflow.md`、`scripts/verify-ai-governance.sh`
- 仓库与公开合规总闸门：`scripts/verify-governance.sh`、`scripts/verify-public-content.sh`、`scripts/ValidateProject.java`
- 安全发布与回退证据链：`scripts/deploy/deploy-tencent-cloud.sh`、`scripts/deploy/deploy-app-release.sh`、`scripts/deploy/verify-release.py`、`docs/safe-release.md`

## 7. 实战经验沉淀（全球化交易所 · 大型电商 · FinCore 一线交付）

- **全球化交易所｜AI 研发工具链落地与核心交付门禁**：推动 AI 辅助编程与自动化测试进入日常研发交付——先把重复研发步骤沉淀为可复用 Skill，再结合 Workflow 与单/多 Agent 拆任务、辅助改代码与补测试；代码合入严格沿用现有工程门禁，经独立测试验证与工程师评审后再合入。同时主持核心技术评审，向技术管理层与业务讲清优先级、风险与预案，将容灾演练、上线检查与事后复盘固化为标准交付环节，并为从零搭建的核心研发团队及跨团队协作落实核心项目主备机制防止交接断档。
- **大型电商平台｜多来源订单迁移双轨验收**：在多来源订单接入核心电商主站的兼容期，坚持新旧接口与业务数据双轨核验，按来源逐笔核对迁移差异；先定位规则或字段差异再执行异常补传，阻断未验证变更扩散至下游履约。
- **FinCore｜机器可审计六道发布闸门**：将交付纪律进一步代码化为六道硬门禁（需求契约追溯 → 容器化零跳过回归 → 双阶段 CR → P3C/SpotBugs 零告警 → Commit/SHA-256 发布包绑定 → 发布前后同机隔离快照自动回退），在真实生产发布窗口成功拦截环境非预期波动并零损自动回退。
