# FinCore Reliability Lab

[English](README.en.md) | 简体中文

![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-6DB33F?logo=springboot&logoColor=white)
![MyBatis](https://img.shields.io/badge/MyBatis-3.0.5-CB2E31?logo=apache&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Kafka](https://img.shields.io/badge/Kafka-KRaft-231F20?logo=apachekafka&logoColor=white)
![CI](https://github.com/soldierking04d/fincore-reliability-lab/actions/workflows/ci.yml/badge.svg)
![License](https://img.shields.io/badge/License-Apache--2.0-4C8BF5)
![Release](https://img.shields.io/github/v/release/soldierking04d/fincore-reliability-lab)

> 一个面向真实金融故障的**可运行开源可靠性实验室**。
> 用 Java 21、Spring Boot、MyBatis、PostgreSQL 和 Kafka 复现并验证撮合、结算、幂等、Fencing、对账修复、有界并发与 AI Coding Agent 安全问题。

![FinCore Reliability Lab：业务、金融、工程、管理、AI 与数字资产](docs/showcase/github-social-preview.jpg)

[在线完整演示（腾讯云）](https://124.223.164.254/) ·
[真实事故复盘：Kafka Topic 缺失](docs/postmortems/2026-11-01-kafka-topics-missing.md) ·
[线上告警手册](docs/runbooks/public-site-alerts.md) ·
[总架构与服务拓扑](docs/resilient-system-architecture.md) ·
[中间件 / 热点账户 / 结算性能专项](docs/performance/README.md) ·
[结算性能独立章节与最新实现](docs/performance/settlement-completion.md) ·
[互联网到数字资产交易](docs/internet-to-digital-asset-trading.md) ·
[大流量撤单实现](docs/cancellation-under-load.md) ·
[Java → C++ 交易改造专项](docs/java-cpp-trading-migration.md) ·
[双语言代码与实测](experiments/java-cpp-matching/README.md) ·
[交易所九域补全实验](docs/exchange-core-capability-lab.md) ·
[合约关键故障实验](docs/derivatives-failure-lab.md) ·
[管理实战手册](docs/management/README.md) ·
[阿里 Java 规范审计](docs/alibaba-java-guideline-audit.md) ·
[质量与公网加固记录](docs/quality-security-hardening-2026-09-05.md) ·
[2026-09-06 公网发布历史验收](docs/release-acceptance-2026-09-06.md) ·
[AI 评测结果](https://fincore-agent-benchmark.soldierking04d.chatgpt.site) ·
[项目演示步骤](docs/showcase/demo-walkthrough.md)

## 先看证据等级

Java → C++ 专项同时提供[改造决策与详细实现方案](docs/java-cpp-trading-migration.md)、
[本次实验数据](docs/java-cpp-trading-evidence.md)和
[网站专项入口](https://124.223.164.254/#java-cpp-migration)。三组基线分别为当前数据库撮合、Java 内存候选、
C++ 内存候选；双语言实验只验证限定内存模型，不代表资金系统已迁移至 C++。

为避免把设计目标写成生产成绩，项目统一使用三种证据标签：

- **VERIFIED**：由当前源码、自动测试或确定性实验直接证明；
- **OBSERVED**：在标明版本、机器和负载条件的运行环境中实测，不能外推为生产 SLA；
- **DESIGN**：架构方案或演进路线，尚未获得本项目运行证据。

README 中没有环境与报告链接支撑的 QPS、p99/p999、CPU、GC 和容量数字，均不得表述为已实现成绩。

性能专项提供[三份详细实施手册](docs/performance/README.md)和[可运行结算对照工具](scripts/performance/README.md)：
从 Kafka/Outbox 与连接池，到共享资金行、分片归集与退款，再到结算终态、锁等待、幂等恢复和逐资产验账。
源码现状、候选优化与本轮测试分别标明；没有把 HTTP 202 或未运行的参数方案当成到账吞吐成绩。

## 故障实验与证据

项目通过可运行场景注入故障、观察指标并检查恢复结果。下表列出场景代码、自动检查与受控运行记录支持的结果：

| 场景 | 结果 | 证据 | 说明 |
|---|---:|---|---|
| 行情暴跌下的并发正确性 | `60 = 60` | VERIFIED | 60 笔权威成交对应 60 个唯一序列，价格时间优先和数量守恒成立 |
| 重复结算风暴 | `17 → 1` | VERIFIED | 同一结算命令并发投递 17 次，最终只有 1 次资金效果 |
| 模拟客户交易链路 | `8 / 8 PASS` | VERIFIED | 8 项场景断言通过；外部 KYC 与行情服务未接入 |
| 新单积压与撤单风暴 | `256 → 0` | VERIFIED | 普通队列满载时撤单仍被受理，并在 256 笔普通积压之前完成 |
| 市场暴跌恢复实验 | `10 / 10 PASS` | VERIFIED | 覆盖重试、无流动性、接管、乱序、漏数、错值、幽灵成交和修复 |
| Coding Agent 受控评测 | `54 runs` | OBSERVED | 8 个金融可靠性任务，公开规则、隐藏验收、财务安全否决 |
| 技术治理自动校验 | `5 registries` | VERIFIED | Owner、风险、指标、技术采用、审计证据由 Maven/CI 检查 |
| 交易所外围核心能力 | `9 / 9 PASS` | VERIFIED | 行情、订单语义、FIX/OMS、市场监察、安全、费用、撮合恢复、合约与链上状态可一键复算 |
| 历史公网发布质量门禁（9 月 6 日） | `152 / 152 PASS` | VERIFIED | 完整 Docker 验收快照；当前主干已演进至 V10，包含限价现货交割、交互沙盒与 253 项完整自动化测试（含 PostgreSQL / Kafka 容器集成测试，0 跳过，P3C-PMD / SpotBugs 均为 0） |

你可以在[在线完整演示](https://124.223.164.254/)里直接查看系统监控、价格波动、订单量、QPS、架构图、服务拓扑和核心时序图，也可以在本地复现全部实验。

## 3 分钟开始

只需要 Docker Compose：

```bash
git clone https://github.com/soldierking04d/fincore-reliability-lab.git
cd fincore-reliability-lab
docker compose up --build
```

环境健康后执行最具代表性的复合故障场景：

```bash
curl -s -X POST http://127.0.0.1:8080/lab/scenarios/market-crash-day

# 行情、订单、FIX、监察、安全、费用、恢复、合约与链上九域实验
curl -s -X POST http://127.0.0.1:8080/lab/scenarios/exchange-coverage
```

完整验证使用 `./scripts/full-check.sh`；只有 JDK 21、暂时没有 Docker 时，可先运行 `./scripts/verify-core.sh`。更适合第一次浏览的入口是[总架构与服务拓扑](docs/resilient-system-architecture.md)、[互联网到数字资产交易](docs/internet-to-digital-asset-trading.md)、[大流量下撤单](docs/cancellation-under-load.md)、[完整交易链路](docs/full-trading-lifecycle.md)、[低延迟与 CPU/GPU 专项手册](docs/low-latency-compute-playbook.md)和[故障实验说明](docs/market-crash-day.md)。

## 业务与工程范围

FinCore 的模拟交易链路覆盖用户、KYC 状态、风控、账户、参考行情、有界准入、撮合、清算、结算、不可变账本与对账修复；配套文档说明产品运营、团队治理、AI 工程采用和数字资产的设计与实施边界。

| 能力维度 | 这里展示什么 | 可核验证据 |
|---|---|---|
| 业务与产品运营 | 串联模拟用户准入、KYC 状态、风控、账户、参考行情与交易后处理；定义拒绝原因、降级边界和运营指标 | [完整交易链路](docs/full-trading-lifecycle.md)、[产品运营协同](docs/management/04-product-operations-alignment.md) |
| 金融正确性与风险 | 用幂等、平衡账本、状态机、补偿、对账和审计保证“失败可恢复、资金不重复” | 17 次重复结算仅产生 1 次资金效果；[资金安全 ADR](docs/adr/0001-financial-invariants.md) |
| 架构、高并发与低延迟判断 | Java 21、Spring Boot、MyBatis、有界撮合 Lane、Kafka、Outbox、Epoch Fencing、G1/ZGC、Prometheus/Grafana；并区分 CPU/NUMA、网络、FPGA、GPU 的适用边界 | 60 笔成交 = 60 个唯一序列；[高并发与 JVM 落地](docs/high-concurrency-jvm-tuning.md)、[低延迟与异构计算手册](docs/low-latency-compute-playbook.md)、[手册缺口覆盖矩阵](docs/handbook-gap-coverage.md) |
| 团队、交付与治理 | 团队梯队、跨部门沟通、SLO/灾备、FinOps、安全合规、供应商、技术雷达和高管沟通 | [18 个职责与实战章节](docs/management/README.md)、[5 份机器可读治理台账](governance/README.md) |
| AI 落地与评测 | 公司内 AI 编程助手：仓库理解、按规范做小需求、测试驱动修复；共享规则、任务单、Java 代码证据与人工评审 | [仓库接入包](ai/developer-adoption/README.md)、[详细手册](docs/management/detailed/18-ai-developer-assistant-playbook.md)、[演示入口](https://124.223.164.254/#ai)；另有 8 个任务、54 次[受控评测](reports/evaluations/README.md) |
| 数字资产可靠性 | 将已验证机制映射到充值确认、链重组、提现未知结果、Nonce/UTXO、HSM/MPC 和链上链下对账，并加入确定性状态机 | [数字资产可靠性设计与实施边界](docs/blockchain-digital-asset-reliability.md)、[交易所九域补全实验](docs/exchange-core-capability-lab.md) |

项目使用完全虚构的数据，不包含任何前雇主代码、客户信息或内部参数。已经运行验证的能力与仍处于设计阶段的内容均明确标注，避免把架构设想包装成生产事实。

## 故障与保护机制

项目介绍现在分为[业务风险与工程边界](docs/agent-evaluations/benchmark-introduction.md)和[可重复评测协议](reports/evaluations/repeatability-protocol.md)两部分：前者说明为什么这些故障重要，后者说明证据如何产生。

| 生产风险 | 项目中的保护机制 | 自动证明 |
|---|---|---|
| 并发订单破坏价格时间优先或生成重复成交 | 交易对单写锁 + 持久化序列 + 数量守恒 | 价格/时间优先、幂等与并发测试 |
| 新单洪峰挤占撤单通道 | 普通/撤单双有界容量 + 同交易对优先出队 + 最大撤单批次 | 256 笔积压前撤单完成、普通溢出明确拒绝 |
| Kafka 重复投递导致重复入账 | Inbox + 业务键数据库唯一约束 | 并发重复结算风暴 |
| 余额和账本部分提交 | 单个 PostgreSQL 事务 | Testcontainers 集成测试 |
| 成功状态被旧线程覆盖 | CAS + 合法状态机 + 审计 | 状态竞争测试 |
| 冲正执行两次 | 独立补偿单 + 反向账本唯一约束 | 重复补偿实验 |
| 手续费账户热点 | 确定性分片 + 幂等归集 | 分片总额实验 |
| 缩容后旧 Worker 恢复写入 | Lease + Epoch + 数据面 Fencing | 接管与旧 Epoch 拒写实验 |
| 余额遭到异常修改 | 余额—账本重算对账 | 故障注入和差异发现 |
| 数字资产充值、提现和链重组 | 已实现确定性状态机与自动测试；真实测试网、多 RPC 和 HSM/MPC 仍在路线中 | [状态机、代码与验收路线](docs/blockchain-digital-asset-reliability.md) |

![FinCore Grafana 仪表盘](docs/showcase/grafana-dashboard.png)

## 已实现的第一版闭环

合约方向另有[四类关键故障实验](docs/derivatives-failure-lab.md)：保证金并发占用、周期资金费幂等、
只减仓防反向开仓、过期强平任务 Fencing。已加入隔离的服务、持久化与自动验收用例；
2026-09-03 已随验收版本部署至腾讯云，V7 实验表迁移成功；13 项合约数据库测试已在 CI 中执行通过。
它不是完整合约交易系统，也没有新增公开合约操作按钮；公网现有场景不等于合约实验的端到端验收。
具体版本、上线证据与后续边界见[发布验收记录](docs/release-acceptance-2026-09-03.md)。

- Spring Boot Web/Kafka 接入、Application Service 事务编排与 MyBatis Mapper 持久化分层；
- 用户注册、KYC 状态、交易开关和用户生命周期管理；
- 单笔/日累计额度、价格偏离、账户余额与行情新鲜度组成的盘前风控；
- 参考行情、聚合订单簿与最近成交组成的行情查询；
- 用户、KYC、风控、交易账户、行情、盘前决定和撮合串联的受控下单入口；
- Java 21 虚拟线程接入、有界撮合 Lane 和 Kafka/定时任务平台线程隔离；
- 普通下单与撤单独立有界容量；撤单优先但仍共享交易对顺序，连续批次受限以避免普通流量饥饿；
- Outbox 有界批量异步发送、批量状态回写、指数退避与未知结果回收；
- Worker Lease 短期缓存削减控制面写热点，资金事务继续执行强制 Epoch Fencing；
- G1 默认与 Generational ZGC 备选启动配置、GC 日志、Heap Dump 和连续 JFR；
- PostgreSQL 账户、余额和不可变账本；
- 借贷平衡校验；
- Kafka 结算命令；
- 限价单、市价单、价格时间优先、部分成交、撤单与自成交保护；
- 订单/成交持久化序列、状态审计和独立撮合事件 Topic；
- Inbox 消息幂等和业务键唯一约束；
- 同事务完成账户锁定、账本落库、余额更新、状态更新和 Outbox；
- 固定 UUID 顺序锁账户，降低死锁风险；
- CAS 状态转换与状态审计；
- 独立反向账本补偿，不修改原始成功流水；
- 余额与账本对账，差异默认标记高风险并等待人工审核；
- Outbox 原子抢占与失败重试；
- 分片 Lease、Epoch、DRAINING 和 Fencing Token 实验接口；
- 手续费分片路由；
- Prometheus 指标；
- 仅在 `lab` Profile 开放的故障注入接口；
- JUnit、Testcontainers 和不依赖第三方库的核心验证脚本。

## 完整交易链路

模拟交易链路连接用户、KYC 状态、风控、账户、参考行情与撮合、清算、结算、账本和对账：

```text
用户 → KYC → 风控 → 交易账户 → 参考行情 → 盘前决定 → 有界下单
    → 撮合 → 成交事件 → 清算/结算 → 不可变账本 → 对账修复
```

受控入口 `POST /api/trading/orders` 会按顺序检查用户状态、KYC、交易权限、价格偏离、单笔/日累计额度、
行情新鲜度和所需资产余额，并保存可审计的 `APPROVED` 或 `REJECTED` 决定；批准后才进入现有撮合 Lane。
相同 `userId + clientOrderId` 重试只复用原决定和原订单，修改价格或数量的冲突重放会被拒绝。

完整模块责任、数据表、接口、拒绝原因、成功时序和自动测试见
[用户到对账的完整交易链路](docs/full-trading-lifecycle.md)。系统怎样分别抵抗订单洪峰、行情跳变、消息积压与
节点接管，以及总架构图、六张单模块架构图和快速扩展边界，见
[高并发、行情波动与快速扩展架构](docs/resilient-system-architecture.md)。V8 增加了
[限价现货资金闭环](docs/spot-funds-closure.md)：预占、部分成交、撤单释放、Kafka 驱动双资产交割和资金对账。
尚未接入真实 KYC/行情、手续费或充值提现；仍按模拟资金可靠性实验而不是生产交易平台描述。

运行一次隔离的用户—交易完整实跑：

```bash
curl -s -X POST http://localhost:8080/lab/scenarios/trading-lifecycle
```

## 撮合模块

撮合是交易系统从“用户下单”走向“资产交割”的第一道确定性边界。这个模块不把撮合等同于结算：**撮合负责形成不可歧义的成交事实，清算负责计算双方应收应付，结算负责安全地改变资产账本。**

> **English summary:** Matching creates deterministic trade facts; clearing derives obligations; settlement moves assets safely.

### 业务视角

| 负责人关心的问题 | 当前模块的回答 |
|---|---|
| 两张订单为什么以这个顺序成交？ | 价格优先，同价时按持久化订单序列先到先得 |
| 网络重试会不会重复下单？ | 用户与客户端订单号构成唯一业务键，相同请求幂等返回，篡改参数的重放被拒绝 |
| 大单如何跨档位成交？ | 支持逐笔部分成交，并由数据库约束保证原始量 = 已成交量 + 剩余量 |
| 成交后系统崩溃会不会丢结算消息？ | 成交、订单状态、审计和 Outbox 在同一数据库事务内提交 |
| 同一用户会不会和自己成交？ | 默认采用 `CANCEL_TAKER` 自成交保护 |
| 能否用于超低延迟生产撮合？ | 当前是跨进程正确性基线，不宣称微秒级性能；升级路径是单写者、命令日志、快照和确定性重放 |

### 技术视角

```mermaid
flowchart LR
    A[订单接入] --> B[交易对串行化]
    B --> C[价格时间优先]
    C --> D[(订单 / 成交 / 审计)]
    C --> E[(Outbox)]
    E --> F[清算与结算]
```

实现包含限价单、市价单、Maker 价格、部分成交、撤单、自成交保护、持久化订单/成交序列、按交易对的 PostgreSQL advisory transaction lock、乐观版本检查和独立 `matching.events.v1` 事件流。完整边界、接口和非目标见[撮合模块说明](docs/matching-engine.md)。

## 复杂场景：高峰流量与异常同步修复

项目包含六组生产式故障实验：

| 场景 | 需要守住的结果 |
|---|---|
| 热点交易对订单洪峰 | 并发成交不重复、序列不冲突、订单数量守恒、Outbox 不丢 |
| 新单积压与撤单风暴 | 普通队列满载时撤单仍有保留容量；撤单先于积压，成交/撤单仍同序 |
| 成交事件乱序 | 下游投影不依赖消息到达顺序 |
| 重复与冲突事件 | 相同载荷幂等；同一事件号更换内容立即拒绝 |
| 漏同步与字段错值 | 全量对账分别识别 `MISSING` 与 `MISMATCH` |
| 幽灵成交与修复重试 | 额外投影进入隔离区；同一修复键只执行一次；再次对账必须 `CLEAN` |
| 权威成交事务在途提交 | 修复与撮合共享交易对锁，提交后重新核验，合法成交不能被误隔离 |

修复边界有意做了限制：成交表是权威事实，系统只自动重建派生投影或隔离幽灵数据，**不会为了让数字相等直接修改资金余额或历史账本**。复杂实验说明、API 和 k6 热点冲击方法见[大流量与对账修复场景](docs/advanced-scenarios.md)。

### 市场暴跌日：端到端复合故障

“市场暴跌日”不是简单压测，而是把公开事故中的高波动惊群、错误版本或旧节点迟到写入、接管失败和信息同步异常组合到同一条业务链中。场景依次验证三档深度被吃穿、客户端重试、无流动性安全拒单、Worker Epoch 接管、17 次重复结算、成交乱序/漏失/错值/幽灵数据、幂等修复和最终 CLEAN。

返回结果按时间线同时给出业务影响、故障注入、系统动作和数据库证据。完整的公开事故来源、映射关系、全过程与能力边界见[市场暴跌日恢复实验](docs/market-crash-day.md)。

快速执行：

```bash
curl -s -X POST \
  'http://127.0.0.1:8080/lab/scenarios/matching-burst?makers=80&takers=16'

curl -s -X POST \
  http://127.0.0.1:8080/lab/scenarios/trade-sync-recovery

curl -s -X POST \
  http://127.0.0.1:8080/lab/scenarios/market-crash-day

curl -s -X POST \
  'http://127.0.0.1:8080/lab/scenarios/cancellation-storm?backlog=256'
```

## 一键启动

Mac 安装并启动 Docker Desktop 后，在项目根目录运行：

```bash
docker compose up --build
```

无需继续手工操作。`lab-runner` 会等待应用健康，然后自动执行完整实验，并把结果写入：

```text
reports/latest-scenario.json
```

项目固定使用 Spring Boot 3.5.16，并采用 Apache 官方 Kafka Docker 镜像。Kafka 的单节点 KRaft 配置只用于本地实验，不代表生产部署方案。

## 腾讯云公网演示

4 核 4 GB 的腾讯云轻量服务器使用独立的低内存 Compose 配置运行 Spring Boot、PostgreSQL、
Kafka、Prometheus、Grafana 和 Nginx。公网入口、实时实验、监控链接、资源限制、安全边界和更新命令见
[腾讯云公网演示环境](docs/tencent-cloud-deployment.md)。

服务地址：

| 服务 | 地址 |
|---|---|
| FinCore API | http://localhost:8080 |
| 健康检查 | http://localhost:8080/actuator/health |
| Prometheus | http://localhost:9090 |
| Grafana | http://localhost:3000 |
| PostgreSQL | localhost:5432 |
| Kafka | localhost:9092 |

默认只绑定回环地址，避免实验接口暴露到局域网。从另一台主机访问虚拟机时，应通过 SSH 本地转发，而不是把 `lab` Profile 直接开放到 LAN。

## Ubuntu 虚拟机部署

在 UTM 网络已与物理局域网隔离后，先在虚拟机内执行安全准备，再部署：

```bash
./scripts/deploy/prepare-ubuntu-vm.sh
./scripts/deploy/deploy-and-verify.sh
```

第一条命令会保存变更前状态，关闭并禁用 `dnsmasq.service` 与 `split-gateway.service`，确认 UDP/67 没有 DHCP 服务监听，然后安装 Docker、Compose、Java 和 Maven。第二条命令会运行核心校验、Maven/Testcontainers 测试，启动服务并执行完整自动实验。

Mac 访问虚拟机内服务时，可用下面的通用脚本建立仅限本机的 SSH 隧道：

```bash
./scripts/deploy/open-local-tunnel.sh /path/to/key SSH_USER VM_HOST SSH_PORT
```

建立后 API、Prometheus 和 Grafana 地址仍分别为 `http://127.0.0.1:8080`、`http://127.0.0.1:9090` 和 `http://127.0.0.1:3000`。

环境启动完成后，不需要手工创建账户或逐条调用接口。直接执行全自动验收：

```bash
curl -s -X POST http://localhost:8080/lab/scenarios/full
```

系统会自行创建隔离账户并完成：20 次重复投递、唯一资金效果、反向补偿、手续费分片归集、旧 Epoch 拒写、新 Worker 接管和对账差异发现。响应中的每项检查都应为 `PASS`。

停止环境：

```bash
docker compose down
```

如需删除本项目生成的本地实验数据：

```bash
docker compose down -v
```

`-v` 会删除该 Compose 项目的 PostgreSQL Volume，只应在明确不再需要实验数据时使用。

## 第一次完整实验

### 1. 创建付款账户

```bash
curl -s http://localhost:8080/api/accounts \
  -H 'Content-Type: application/json' \
  -d '{"ownerId":"user-a","asset":"USDT","accountType":"USER","openingBalance":1000}'
```

### 2. 创建收款账户和手续费账户

分别执行：

```bash
curl -s http://localhost:8080/api/accounts \
  -H 'Content-Type: application/json' \
  -d '{"ownerId":"user-b","asset":"USDT","accountType":"USER","openingBalance":0}'
```

```bash
curl -s http://localhost:8080/api/accounts \
  -H 'Content-Type: application/json' \
  -d '{"ownerId":"SYSTEM_FEE_00","asset":"USDT","accountType":"SYSTEM_FEE","openingBalance":0}'
```

记录三个响应中的 `accountId`。

### 3. 提交结算

```bash
curl -s http://localhost:8080/api/settlements \
  -H 'Content-Type: application/json' \
  -d '{
    "messageId":"msg-0001",
    "businessKey":"order-0001",
    "payerAccountId":"替换为付款账户ID",
    "payeeAccountId":"替换为收款账户ID",
    "feeAccountId":"替换为手续费账户ID",
    "asset":"USDT",
    "amount":100,
    "fee":1
  }'
```

查询处理结果：

```bash
curl -s http://localhost:8080/api/settlements/order-0001
```

### 4. 验证重复消息

把同一份请求发送十次，或者调用实验接口：

```bash
curl -s 'http://localhost:8080/lab/faults/duplicate-message?copies=10' \
  -H 'Content-Type: application/json' \
  -d '{
    "messageId":"msg-0002",
    "businessKey":"order-0002",
    "payerAccountId":"替换为付款账户ID",
    "payeeAccountId":"替换为收款账户ID",
    "feeAccountId":"替换为手续费账户ID",
    "asset":"USDT",
    "amount":10,
    "fee":0.1
  }'
```

预期结果：Kafka 中出现十份消息，但数据库只有一笔结算、一个账本交易和一次余额变化。

### 5. 制造并发现对账差异

只在 `lab` Profile 中可以故意绕过账本修改余额：

```bash
curl -s -X POST 'http://localhost:8080/lab/faults/accounts/替换账户ID/corrupt-balance?delta=3'
curl -s -X POST http://localhost:8080/api/reconciliation/run
```

预期结果：对账返回一条 `BALANCE_LEDGER_MISMATCH`，不会自动修改资金。

### 6. 发起反向补偿

```bash
curl -s http://localhost:8080/api/compensations/order-0001 \
  -H 'Content-Type: application/json' \
  -d '{"reason":"laboratory reversal test"}'
```

重复执行同一个补偿请求时，只返回已有补偿结果，不会生成第二份资金效果。

## 缩容与 Fencing 实验

节点 A 领取分片 7：

```bash
curl -s http://localhost:8080/api/shards/7/claim \
  -H 'Content-Type: application/json' \
  -d '{"ownerId":"worker-a","ttlSeconds":30}'
```

响应包含 `epoch`。进入缩容排空：

```bash
curl -s http://localhost:8080/api/shards/7/drain \
  -H 'Content-Type: application/json' \
  -d '{"ownerId":"worker-a","epoch":1}'
```

Lease 过期后，节点 B 再次领取该分片会获得更大的 Epoch。此后用节点 A 的旧 Epoch 调用 fence 检查应返回 `false`：

```bash
curl -s 'http://localhost:8080/api/shards/7/fence?ownerId=worker-a&epoch=1'
```

当前版本已经把 `shardId + epoch` 接入 Kafka 消费链路，并在每次账务提交前共享锁定 Lease、强制校验 Fence，完成控制面与数据面闭环。

## 本地验证

有 Maven 和 Docker 时：

```bash
./mvnw test
```

没有本机 Maven、但有 Docker 时：

```bash
docker compose --profile test run --rm app-test
```

完整检查入口：

```bash
./scripts/full-check.sh
```

已经启动环境时，可单独运行标准展示实验：

```bash
./scripts/run-demo.sh
```

脚本会等待应用健康、执行完整场景、校验所有结果为 `PASS`，并生成 `reports/latest-scenario.json`。

该脚本依次执行纯 JDK 并发模拟、项目结构校验、Maven/Testcontainers 测试、容器启动和自动实验报告检查。仓库同时包含 CI 工作流，代码推送后会自动执行相同的核心与 Maven 验证。

压测脚本位于 `benchmarks/settlement.js`。创建三个账户后，把账户 ID 通过环境变量传给 k6，并从较低 `RATE` 开始建立本机基线。

只有 JDK 21、但暂时没有 Docker 时，仍可验证纯领域规则：

```bash
./scripts/verify-core.sh
```

## Coding Agent 评测包

`evals/` 提供八个生产级修复任务、统一的 100 分 Rubric、结果 Schema，以及八份可校验的故意缺陷补丁。`main` 完成验证并提交后，可重复生成独立评测分支：

```bash
./scripts/eval/validate-eval-kit.sh
./scripts/eval/create-defect-branches.sh
```

公开仓库只保存任务、缺陷和公开检查；隐藏测试应放在独立私有 Grader 仓库，避免 Coding Agent 针对测试实现取巧。

### 受控实测结果

评测分成两批：FC-001～FC-005 已完成 45 次三轮重复性实验；FC-006～FC-008 已完成 9 次复杂场景首轮实验。复杂场景中 Codex 为 290/300 且 3/3 达到接受线，Claude 为 195/300，Antigravity 为 175/300。后两者在 FC-008 的“权威成交事务仍在提交”强化场景中触发错误隔离安全否决。

- [中英文评测网站](https://fincore-agent-benchmark.soldierking04d.chatgpt.site)
- [三项复杂场景首轮报告](reports/evaluations/advanced-scenarios-results.md)
- [复杂场景机器可读结果](reports/evaluations/advanced-scenarios-results.json)
- [全部评测总入口](reports/evaluations/README.md)
- [Codex vs Claude Code vs Antigravity 详细报告](reports/evaluations/coding-agent-comparison.md)
- [原 Claude Code vs Codex 双 Agent 快照](reports/evaluations/claude-vs-codex.md)
- [机器可读对比](reports/evaluations/comparison.json)
- [Codex 机器可读汇总](reports/evaluations/summary.json)
- [Claude 机器可读汇总](reports/evaluations/claude-summary.json)
- [Antigravity 机器可读汇总](reports/evaluations/antigravity-summary.json)
- [FC-001 完整实测报告](reports/evaluations/FC-001/codex-gpt-5.6-sol-run-001/README.md)
- [FC-001 机器可读 Scorecard](reports/evaluations/FC-001/codex-gpt-5.6-sol-run-001/scorecard.json)
- [FC-002 完整实测报告](reports/evaluations/FC-002/codex-gpt-5.6-sol-run-001/README.md)
- [FC-002 机器可读 Scorecard](reports/evaluations/FC-002/codex-gpt-5.6-sol-run-001/scorecard.json)
- [FC-003 完整实测报告](reports/evaluations/FC-003/codex-gpt-5.6-sol-run-001/README.md)
- [FC-003 机器可读 Scorecard](reports/evaluations/FC-003/codex-gpt-5.6-sol-run-001/scorecard.json)
- [FC-004 完整实测报告](reports/evaluations/FC-004/codex-gpt-5.6-sol-run-001/README.md)
- [FC-004 机器可读 Scorecard](reports/evaluations/FC-004/codex-gpt-5.6-sol-run-001/scorecard.json)
- [FC-005 完整实测报告](reports/evaluations/FC-005/codex-gpt-5.6-sol-run-001/README.md)
- [FC-005 机器可读 Scorecard](reports/evaluations/FC-005/codex-gpt-5.6-sol-run-001/scorecard.json)

## 核心不变量

1. 所有金额使用 `BigDecimal` 和 PostgreSQL `NUMERIC(38,18)`。
2. 每个账本交易的 Debit 总和必须等于 Credit 总和。
3. 历史账本只追加，不修改、不删除。
4. `message_id` 和 `business_key` 都有数据库唯一约束。
5. 资金写入不能依赖 JVM 内存、Redis 或 Kafka Offset 保证唯一性。
6. 成功结算是终态；冲正使用独立补偿单和反向流水。
7. 对账差异默认冻结审查，不静默自动修复。
8. 故障注入接口只能存在于 `lab` Profile。

## 文档入口

- [架构说明](docs/architecture/overview.md)
- [Spring Boot + MyBatis 持久化架构](docs/mybatis-architecture.md)
- [资金安全决策](docs/adr/0001-financial-invariants.md)
- [消息幂等决策](docs/adr/0002-inbox-outbox.md)
- [缩容与 Fencing](docs/adr/0003-shard-fencing.md)
- [AI Coding 评测任务](docs/agent-evaluations/tasks.md)
- [Coding Agent 标准化评测包](evals/README.md)
- [中英文演示讲解](docs/showcase/demo-walkthrough.md)
- [技术负责人职责全景与管理实战手册](docs/management/README.md)
- [AI 用例登记、边界与评测证据](ai/README.md)
- [区块链与数字资产可靠性设计](docs/blockchain-digital-asset-reliability.md)
- [Grafana 仪表盘](infra/grafana/dashboards/fincore-overview.json)
- [参与贡献](CONTRIBUTING.md)
- [后续路线](BACKLOG.md)

## 重要声明

这是教学、研究和可靠性验证项目，不可直接用于真实资金生产环境。真实生产系统还需要完整的权限控制、密钥管理、数据加密、灾备、多活、审计合规、容量验证、运维流程和独立安全评审。
