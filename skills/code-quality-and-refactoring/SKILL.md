---
name: code-quality-and-refactoring
description: 执行代码审查（PR Code Review / 双阶段规范与质量评审）、遗留代码安全重构、TDD 先红后绿修 Bug、变体扫描（Variant Analysis）、响应 CR 反馈与静态分析零容忍门禁时使用；触发词包括代码优化、Code Review、CR、重构、NPE 防护、P3C、SpotBugs、削弱测试。不适用于数据库索引与压测调优（请转交 high-concurrency-performance）或端到端交付完成与发布前流程评审（请转交 process-review-and-delivery-gate）。
---

# 核心代码审查（两阶段 CR）、安全重构与可测试性治理 Skill

> **铁律（Iron Law）**：修 Bug 必先写出改动前确定失败的 TDD 回归测试；PR 审查强制执行**两阶段分离（先审需求与不变量合规，再审代码与并发质量）**且基于精确 `BASE_SHA..HEAD_SHA` Diff 交由独立只读视角核验；收到评审意见禁止盲目附和，必须按 `READ → UNDERSTAND → VERIFY → EVALUATE → RESPOND` 核对代码事实。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 发起或执行 PR Code Review（覆盖人工编写与 Coding Agent 生成的候选代码）；
  - 接收外部/同事/审查者的 Code Review 反馈并决定修改或反驳；
  - 重构高耦合遗留核心模块、治理 NPE/吞异常/边界漏洞或落地静态分析门禁（P3C-PMD / SpotBugs / `tsc` / `oxlint`）。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 聚焦 SQL 执行计划、热点行锁拆分与吞吐/p99 压测 → 转交 `high-concurrency-performance`；
  - 聚焦需求文档边界澄清与测试合同制定 → 转交 `requirement-intake-and-contract`；
  - 聚焦端到端交付完成度声明、CI 制品与发布流程闸门评审 → 转交 `process-review-and-delivery-gate`。

## 2. 强制红线与不变量

1. **先立测试网，再动业务代码**：修缺陷必须先写改动前必失败的精准回归单测并亲眼验证红灯原因；重构前先锁定现有行为基线。
2. **禁止为过构建而削弱测试或关规则**：严禁删除断言、跳过容器测试、调低覆盖率门槛或随手加 `@SuppressWarnings` 掩盖静态分析告警。
3. **两阶段隔离评审，拒绝“自己写完自己扫一眼”**：优先派遣独立只读 Subagent（仅给精准需求契约 + `git diff BASE_SHA..HEAD_SHA`，不带冗长历史情绪），严禁在同一轮混查风格与需求合规导致漏掉核心逻辑偏差。
4. **发现一处缺陷必做变体扫描（Variant Analysis）**：修完一个边界 Bug（如 `payee == feeAccount` 或跨块宽泛正则）后，必须全仓库搜索同类调用点与相似模式，一并消除同族隐患。
5. **三振架构止损（Three-Strikes Rule）**：同一缺陷或重构回归连续尝试 3 次修复仍未根治时，强制停止局部打补丁，退回审视底层架构与状态机不变量。
6. **最小差异提交（Minimal Diff）**：功能变更与纯结构重构分开提交，杜绝顺手大面积格式化淹没真正风险点。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：锁定精确变更范围（拒绝盲看 `HEAD~1`）
```bash
BASE_SHA=$(git merge-base HEAD origin/main)
HEAD_SHA=$(git rev-parse HEAD)
git diff --stat "${BASE_SHA}..${HEAD_SHA}"
git diff "${BASE_SHA}..${HEAD_SHA}"
```
- 核对变更文件清单、事务边界注解（`@Transactional(rollbackFor = Exception.class)`）、数据库约束与公开 API 兼容性。

### Phase 2：两阶段对抗式 Code Review（借鉴 `superpowers` + `trailofbits`）
- **Stage 1：Spec & Invariant Compliance（规范与不变量审查，不挑格式）**
  - 对照需求契约与 `AGENTS.md` 13 条金融红线：是否漏掉需求条款、是否擅自多写未要求功能（Scope Creep）、是否触碰 `float/double` 算钱、是否绕过数据库唯一键/锁序/事务边界/Kafka Fencing？
  - Stage 1 存在 `Critical` 未闭环时，直接打回，不进入 Stage 2。
- **Stage 2：Code Quality, Concurrency & Security Review（6 项硬查 + 严重度分级）**
  1. **空值与更新行数**：查询/加锁返回值判空、状态更新校验影响行数 `== 1`、严禁 `catch (Exception)` 后返回成功；
  2. **并发与同账户边界**：检查 `payee == feeAccount` 合并校验、整数溢出（`int` 乘积先转 `long`）、无界队列与持锁冗余 SQL；
  3. **观测与安全**：事务指标走 `afterCommit`、日志含业务键零密钥、前端零 `dangerouslySetInnerHTML` 且符合 `tsconfig` 与 React Compiler 规则；
  4. **变体扫描（Variant Analysis）**：对每一个发现的缺陷模式执行全仓 `grep`/语义复查；
  5. **纯逻辑解耦**：核算、状态机迁移与规则裁决抽离为无副作用纯函数，便于毫秒级边界单测；
  6. **分级输出**：所有发现按 `Critical`（阻断合并）/ `Important`（合并前须修或显式签字豁免）/ `Minor`（可记录后续优化）精确标出文件路径与行号。

### Phase 3：处理评审反馈的五步反奉承协议（Receiving Code Review）
收到人类或独立评审 Agent 反馈时，严禁脱口而出“您说得全对，马上改”，必须依次执行：
1. `READ`：通读全部意见与上下文，不遗漏关联条目；
2. `UNDERSTAND`：用工程术语复述对方指出的具体风险机制；
3. `VERIFY`：回到真实代码与测试中验证该问题是否真实存在；
4. `EVALUATE`：判断建议是否违背仓库架构不变量、YAGNI 原则或破坏兼容性（若评审意见有误，用代码和实测证据礼貌且坚定地技术反驳）；
5. `RESPOND`：按 `Critical → Important → Minor` 顺序逐项修复并附新鲜测试证明。

### Phase 4：全绿自动化静态分析与回归门禁
```bash
./scripts/verify-code-conventions.sh
./mvnw -B test pmd:check spotbugs:check
```
（前端改动同步执行 `npm test`、`npx tsc --noEmit`、`npx oxlint` 与生产构建，必须 0 错误 0 跳过。）

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “只改了 5 行小逻辑，没必要先写失败单测，也不用跑独立 CR” | 拒绝。线上严重事故往往源于 5 行漏判空或改错边界条件；小改动同样必须过 TDD 与静态门禁。 |
| “这个静态分析告警是误报，加个 `@SuppressWarnings` 先让 CI 绿了” | 拒绝。默认把 P3C-PMD/SpotBugs/Oxlint 告警当真缺陷排查；除非有书面架构豁免理由，严禁静音告警。 |
| “评审者提的建议我都照改吧，省得争论浪费时间” | 拒绝。盲目迎合会引入过度设计或破坏既定不变量；必须按 `VERIFY → EVALUATE` 用事实说话。 |
| “这处 Bug 修好了就收工，别处应该没有同样写法” | 拒绝。同一开发习惯或 AI 生成模板极易在多处复制同类漏洞；必须做一次变体扫描（Variant Analysis）斩草除根。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `DIFF_SCOPE`: `BASE_SHA..HEAD_SHA` 及变更文件数
- `STAGE1_SPEC_RESULT`: 通过 / 偏差清单（引用 `REQ` 或 `AGENTS.md` 条款）
- `STAGE2_FINDINGS`: 分级列出 `Critical / Important / Minor`（精确 `file:line` + 变体扫描结果）
- `FRESH_EVIDENCE`: 静态分析与测试实跑零跳过结果
- **上下游交接**：
  - 上游需求契约 ← `requirement-intake-and-contract`
  - 发现慢查询/锁竞争瓶颈 → `high-concurrency-performance`
  - 代码审查全绿后进入交付总闸门 → `process-review-and-delivery-gate`

## 6. 仓库可执行门禁与实证锚点

- 规范与静态门禁：`AGENTS.md`、`scripts/verify-code-conventions.sh`、`src/test/java/dev/fincore/CodeConventionTest.java`
- 安全重构与边界回归实证：`CompensationServiceTest.java`、`FinancialBoundarySafetyTest.java`、`MatchingServiceOptimizationTest.java`
- AI 编码红线守卫：`ai/developer-adoption/common-workflow.md`、<https://124.223.164.254/#ai-guardrail-sandbox>

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所核心模块安全重构与边界兜底）**：在不动线上稳定性的前提下重构高耦合交易/清结算核心代码，通过“先补边界回归测试网 → 拆纯领域模型 → 变体扫描消灭同类隐式 NPE/同账户校验漏项/跨块正则误判 → 零跳过容器测试 + P3C/SpotBugs 0 告警”实现安全演进`[确认槽位：重构模块规模与缺陷率变化]`。
- **场景 B（跨行业迁移——电商/互联网大中型遗留系统治理）**：将“两阶段 CR + Minimal Diff + 变体扫描 + 纯函数解耦”体系复用于电商订单中心、营销结算与互联网核心中台治理，解决祖传代码不敢改、改一处崩三处的困局`[确认槽位：曾主导治理的核心服务数量]`。
- **场景 C（技术负责人 / Tech Lead 视角——CR 文化与 AI 编码质量体系）**：把团队 Code Review 从“看个人习惯挑缩进”升级为“机器管规范（P3C/SpotBugs/Oxlint/契约单测）+ 独立双阶段评审管不变量与并发安全”，并建立 Coding Agent 生成代码的强制对抗审查闭环，兼顾研发提效与金融级代码底线`[确认槽位：团队人数与 CR/CI 门禁落地成果]`。
