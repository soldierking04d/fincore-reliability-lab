---
name: config-distribution-and-rollout
description: 设计、变更或发布分布式动态配置（交易对参数、风控限额、手续费率、限流熔断开关、Nginx 路由、Prometheus 告警规则、Docker Compose 制品清单）时使用；触发词包括配置分发、配置中心、热更新、灰度发布、版本号漂移、LKG 兜底、秒级回退。不适用于代码级业务逻辑重构（请转交 code-quality-and-refactoring）或线上突发故障应急止血（请转交 daily-stability-and-sre）。
---

# 配置分发、版本灰度与秒级回退治理 Skill

> **铁律（Iron Law）**：**Validate-Before-Apply（先校验后下发）**；配置中心抖动或返回空内容时必须无缝维持本地**最后已知良好快照（LKG）**，严禁空配置穿透风控；高危资金/风控/路由配置禁止一步全量且必须具备一键秒级回退方案。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 变更业务动态参数（交易对上下架、价格笼子、风控阈值、费率、营销开关、灰度白名单）；
  - 变更基础运行与发布配置（限流 QPS、连接池大小、Prometheus 告警规则、Nginx 路由、Compose 覆盖与制品清单）；
  - 改造多实例/多机房配置推拉同步、原子热切换与版本一致性巡检机制。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 涉及业务代码重构与 PR 审查 → 转交 `code-quality-and-refactoring`；
  - 涉及 SQL 索引与热点账户架构优化 → 转交 `high-concurrency-performance`；
  - 涉及全流程交付完成度复核与发布总闸门 → 转交 `process-review-and-delivery-gate`。

## 2. 强制红线与不变量

1. **普通配置与敏感密钥彻底隔离**：密码、私钥、管理令牌仅存受控 KMS / `0600` 权限环境，严禁提交 Git、打印日志或打包进前端静态产物。
2. **强 Schema 与跨字段校验前置**：拒绝类型错误、越界值与跨字段逻辑冲突（如 `cancelQueue >= queuePerLane`、Nginx 语法错误、Prometheus 告警语法或逻辑失效）。
3. **版本单调递增 + Copy-On-Write 原子切换**：推送携带单调版本号与 SHA-256 摘要，禁止旧版本乱序覆盖新版本；节点内部用不可变快照整体替换，杜绝单次请求读到“半旧半新”撕裂配置。
4. **断网/空配置 LKG 兜底**：配置中心超时或返回空列表时直接拒收并告警，继续使用本地已验证 LKG 快照运行。
5. **单机多项目物理隔离与单文件 inode 保护**：单文件容器 bind-mount 更新时保留 inode（禁止粗暴 `mv` 替换）并执行 `nginx -t && nginx -s reload`；绝不误动同机其他项目配置或容器。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：配置三级分类与审批门禁
- **L1 资金/风控红线配置**（费率、风控限额、价格笼子、提现开关）：强校验 + 变更 Diff 预览 + 双人审批 + 单标的/小流量灰度 + 审计留痕；
- **L2 流量/运行调控配置**（限流阈值、连接池、降级开关、告警阈值）：预设上下限硬护栏 + 实时指标联动；
- **L3 基础设施与发布配置**（Nginx、Compose、制品清单）：Git 版本化 + CI 门禁 + 前后 SHA-256 核验。

### Phase 2：推拉结合同步与版本收敛校验
- 采用「Push 实时推送 + 周期 Pull 对账 + 版本号/SHA-256 比对」，修复长连接断连导致的单节点配置漂移；
- 暴露只读生效版本号指标，实时监控集群内 100% 实例版本一致收敛。

### Phase 3：灰度生效、无感重载与可执行校验
- 先在单标的/金丝雀节点观察拒绝率、错误率与延迟，确认无回归再分批扩量；
- 在仓库或发布链路执行配置与契约验证：
  ```bash
  ./scripts/verify-governance.sh
  ./scripts/verify-public-alerts.sh
  ```
  （Nginx 变更必跑 `nginx -t`；前端与路由联动变更必跑契约单测验证无 403/路径错位。）

### Phase 4：变更快照留档与秒级回退触发
- 每次下发自动保存变更前完整快照与 Diff 审计；
- 一旦核心错误率、拒绝率或延迟触发预设红线，立即按上一版本快照执行一键回退，并复核全部实例版本号归位。

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “只是线上改个费率/限流数字，不发代码，不用走评审和灰度” | 拒绝。生产 P0 故障中“配置误变更”占比极高；L1/L2 配置必须过 Schema 校验、Diff 审批与灰度验证。 |
| “配置中心连不上先返回默认空对象，让服务能启动就行” | 拒绝。空配置会把风控白名单或限额清零/放开，造成灾难性穿透；必须走本地 LKG 快照兜底或启动期 Fail-Fast。 |
| “只改了 Nginx 一行路径，直接 `mv` 覆盖然后 reload 就行” | 拒绝。Docker 单文件挂载 `mv` 会变更 inode，容器内进程读不到新内容；必须原地写入并先跑 `nginx -t`。 |
| “前端静态包重新覆盖一下就行，不用核对后端 Commit 和 SHA-256” | 拒绝。前后端版本错位会导致 API 契约崩溃；必须同 Commit 绑定并经 `verify-release.py` 逐文件核验。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `CONFIG_ROLLOUT_PLAN`: 风险分级（L1/L2/L3）/ Schema 校验结果 / 灰度步骤 / 版本收敛核验方式 / 一键回退快照路径
- **上下游交接**：
  - 上游业务参数需求 ← `requirement-intake-and-contract`
  - 下游发布总闸门核验 → `process-review-and-delivery-gate`
  - 下游上线后巡检与告警守卫 → `daily-stability-and-sre`

## 6. 仓库可执行门禁与实证锚点

- 路由与告警配置校验：`infra/nginx/cloud.conf`、`infra/prometheus/alerts.yml`、`alerts.test.yml`、`scripts/verify-governance.sh`
- 发布与 SHA-256 完整性校验：`scripts/deploy/deploy-app-release.sh`、`scripts/deploy/verify-release.py`、`docs/safe-release.md`

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所高频业务参数与风控配置分发）**：针对交易对参数、精度、价格笼子、费率与提现风控阈值等高敏配置，设计“分级审批 + Push/Pull 双保险 + 节点不可变快照原子切换 + 本地 LKG 兜底 + 版本漂移告警”，实现秒级热生效与零配置穿透故障`[确认槽位：覆盖集群实例数与核心配置规模]`。
- **场景 B（跨行业迁移——电商大促开关 / 互联网灰度治理）**：将这套配置治理范式平滑复用到电商大促降级开关、活动限流阈值、支付路由切流与多机房灰度放量，彻底消除“改配置引发全站雪崩”与“单机节点配置不一致导致的诡异偶发 Bug”`[确认槽位：大促开关或网关路由治理经历]`。
- **场景 C（技术负责人 / Tech Lead 视角——把变更风险关进制度笼子）**：推行“配置即代码（Config-as-Code）”与“高危变更双人复核 + 自动回退演练”制度，并把 Nginx/Prometheus/制品清单校验全部塞进 CI 门禁，将团队配置类线上事故率降至极低水平`[确认槽位：团队变更治理前后对比]`。
