# 交易所全链路：从用户、资产到账到交易、交割与恢复

本文把用户中心、合规、资产、行情、现货、杠杆、合约、撮合、清算结算、托管、财务、数据、运营和可靠性放在同一条责任链上。重点是每一步接收什么、形成什么事实、谁有权改变资金、失败后怎样恢复，以及本仓库哪些代码可以证明这些约束。

文中的金额、价格、费率、确认阈值和容量示例均为模拟，不能作为任何真实平台的交易规则。产品条款、链的最终性机制与适用监管要求必须分别确定。下文“目标设计”是本文给出的工程方案；引用的官方资料用于核实术语和协议语义，不表示本项目已经接入该机构或软件。

> 可操作入口：[模拟交易操作台](https://124.223.164.254/#exchange-system-live)。账户从零开始，用有限模拟资金完成开户、入金、现货与线性合约撮合、异步交割及出金。操作记录、订单、成交、资金分桶、仓位和分录保存在 PostgreSQL；本会话暂停交割、重复消息及回执丢失可以操作验证。它是独立资金域，不接真实托管或主网。具体步骤、验收与限制见[操作台说明](interactive-exchange-sandbox.md)。

## 1. 先确定系统边界与事实等级

FinCore 当前是 **Java 21 / Spring Boot 单体应用，使用 PostgreSQL、MyBatis、事务 Outbox 和 Kafka**。应用服务按领域分包，不能把分包画成已经独立部署的一组微服务。Redis、JVM Map、页面、Kafka offset、分析仓库均不能替代最终金融账本。

| 等级 | 本仓库已有内容 | 可以证明的范围 | 尚未完成的接线 |
|---|---|---|---|
| 现货持久化链路 | `TradingLifecycleService`、`MatchingService`、`SpotFundsService`、`SpotDeliveryService`、V6/V8 | 实验用户/KYC、风险决定、可用/预占/在途、部分成交与撤单、Outbox/Kafka、有围栏双资产原子交割、对账冻结 | 真实身份与行情供应商、真实充值、完整登录授权、真实托管、生产业务条款 |
| 独立合约 lab | `DerivativesLabService`、`DerivativesLabMapper`、V7 的 `lab_derivative_*` 表 | 保证金预算、周期资金费快照、Reduce-only、已实现盈亏、标记价检查、强平准入与 Epoch | 实际合约下单撮合、强平成交、保险基金、ADL、阶梯和组合保证金；每风险账户只建一个净仓位 |
| exchange 领域实验 | `src/main/java/dev/fincore/exchange/` 九个模型 | 订单规则、API 签名、行情序列、FIX 收敛、手续费、监察、恢复日志、风险瀑布、充提状态的可复算行为 | 数据库持久化、真实协议网关、分布式协调；部分模型持有内存状态，不能作权威账本 |
| 链上独立实验 | `experiments/chain-execution/` | PAPER 内核使用独立 H2 文件库验证合成意图、占用、未知结果与最终记账；READ_ONLY 读取固定网络并检查无签名交易；工作台可做公开地址连接、报价和无签名模拟 | 没有真实签名或广播执行链路；PAPER 不接主网，查询/模拟不写 PAPER 账本，也不等于真实成交 |
| 全链路目标设计 | 本文的资金账户划转、借贷、交割期货、托管、数据平台、运营治理等方案 | 定义下一步接口、不变量、故障策略和验收条件 | 不把设计方案记为已实施功能，不从示意图推导性能或收益 |

本手册核对的是源码和测试存在及其断言范围，不声称本轮重新运行了所有集成测试、完成真实链上交易或验收了一家生产交易所。某版本是否部署、测试是否跳过、某次故障演练是否成功，应读取对应发行与验证记录。

## 2. 一张整体图：业务面、资金面、控制面和恢复面

下图是全业务责任图。实线表示业务依赖；“目标”表示待接入能力。框不是部署单元。现有 Java 单体仍只有一套应用进程边界，数据库事务是当前现货资金闭环的关键一致性边界。

```mermaid
flowchart TB
    U[Web / App / API / 机构 OMS] --> IAM[用户 / 身份 / API 权限]
    IAM --> COM[合规 / 账户风险 / 盘前准入]
    CHAIN[公链节点与索引器 目标] --> CUST[充提与托管 目标]
    CUST --> FUND[资金账户 / 权威账本]
    FUND --> XFER[资金与交易风险账户划转 目标]
    XFER --> SPOT[现货预占 / 委托 / 撮合]
    XFER --> DERIV[合约保证金 / 仓位 目标]
    MD[行情源 / 指数 / 标记价] --> COM
    MD --> DERIV
    COM --> SPOT
    COM --> DERIV
    SPOT --> TRADE[不可变成交事实]
    DERIV --> TRADE
    TRADE --> CLEAR[清算：义务 / 费用 / 风险]
    CLEAR --> SETTLE[结算：资金与仓位最终落账]
    SETTLE --> FUND
    SETTLE --> RECON[成交 / 账本 / 托管 / 财务对账]
    TRADE --> PUB[盘口 / 成交流水 / 用户回报]
    FUND --> DATA[CDC / 流批 / 数据质量 目标]
    TRADE --> DATA
    OPS[运营 / 上下市 / 参数审批 / 客服] -.版本与授权.-> IAM
    OPS -.产品与风险配置.-> COM
    SRE[SRE / 安全 / 容灾 / 审计] -.恢复与证据.-> SETTLE
    SRE -.恢复与证据.-> CUST
    RECON --> CASE[差异隔离 / 调查 / 授权补偿]
```

所有跨域接口要先回答四个问题：谁是事实所有者、什么条件下可确认、用哪个业务键去重、哪一种补偿允许恢复。不能用“消息已经发出”替代“资金已经提交”，也不能用“客户端超时”替代“业务失败”。

### 2.1 当前实际部署逻辑

```mermaid
flowchart LR
    HTTP[受控 HTTP 委托] --> COORD[TradingOrderCoordinator 有界准入]
    subgraph JAVA[一个 Spring Boot 应用进程]
        COORD --> LIFE[TradingLifecycleService]
        LIFE --> MATCH[MatchingService]
        MATCH --> FUNDS[SpotFundsService]
        PUB[OutboxPublisher]
        LISTEN[SettlementListener]
        LISTEN --> DVP[SpotDeliveryService]
        LEASE[ShardLeaseService 围栏]
        LEASE --> DVP
    end
    LIFE --> PG[(PostgreSQL 用户 / 风险 / 订单 / 成交 / 账本 / Inbox / Outbox)]
    MATCH --> PG
    FUNDS --> PG
    PG --> PUB
    PUB --> K[Kafka 至少一次投递]
    K --> LISTEN
    DVP --> PG
    PG --> R[查询与对账]
```

Outbox 发布不与 PostgreSQL 提交、Kafka 确认组成一个跨系统原子事务。发布成功后进程宕机仍可能重复发布，因此接收侧以 Inbox 和业务唯一键消除重复资金效果。Kafka 承载通知，实际交割金额和账户腿从数据库的权威成交/交割事实读取。

## 3. 完整主路径：一次现货交易怎样闭合

### 3.1 从开户到提现的连续步骤

1. 用户注册并建立身份、国家/地区、KYC、账户状态、权限和风险档案。身份审核、产品准入、API 权限互相独立，任一不满足都不能进入交易热路径。
2. 分配指定链与资产的充值地址或 Memo/Tag。索引器识别转账事件并等待链策略要求的确认/最终性；通过合规筛查后，以唯一充值业务键记入资金账户。此步是目标设计，当前 Java 现货用模拟期初资金。
3. 用户把资金账户的可划转资产转入交易账户；转入合约时还需校验抵押品、折扣和风险域。划转两边同一权威账本记录，不能一边成功一边凭消息补余额。
4. 委托先由 `TradingOrderCoordinator` 进入有界 Lane；队列满时直接拒绝，尚未形成财务预占。Lane 内调用带事务的 `TradingLifecycleService.place`，再检查用户、参考行情与风险。当前现货受控入口只接受有价格保护的限价单；没有保护的市价单被拒绝。
5. 事务先锁请求业务键与交易对，按 `userId + clientOrderId` 查重并核对原始参数，再锁风险档案计算额度并读取可用额。当前实现先在同一事务内计算/写入撮合结果，再由 `SpotFundsService.capture` 按 UUID 顺序锁相关付款账户、复核最新可用额并写预占/在途。可用额在并发下变少时整笔事务回滚；批准决定、订单、成交、交割计划和 Outbox 都不会单独留下假成功。
6. 撮合按交易对的确定顺序执行，价格优先、同价时间优先，成交用 Maker 价格。部分成交产生独立成交编号；剩余量可留在簿上或按订单语义取消。用户撤单只能撤未成交部分。
7. 每笔已成交部分把对应本金由“委托预占”转为“成交在途”，价格改善立即释放差额。撤单只释放剩余委托预占，不释放已成交在途。
8. Outbox 通知经 Kafka 到达有有效 Epoch/Lease 的 Worker。Worker 锁定该成交的交割记录和四个资产账户，在一个 PostgreSQL 事务中完成两种资产的平衡分录、余额、在途消耗、交割状态、Inbox 和新 Outbox。
9. 用户回报分开显示订单状态、累计成交、剩余数量和交割状态。`FILLED` 说明撮合数量完成；只有对应 `SETTLED` 才说明该笔实验双资产交割完成。
10. 对账分别核对成交→交割、账户总额→账本、预占→委托、在途→待交割、用户资产负债→托管资产。差异先冻结和调查，获批纠正追加反向分录或修复派生投影。
11. 交易完成后可把可划转额移回资金账户，再申请提现。提现经安全与合规审批、原子预占、签名、广播、确认后，才能最终销账。超时保持未决，不能重复支付。当前尚未把真实充提接到现货账本。

```mermaid
sequenceDiagram
    participant C as 用户
    participant G as 有界Lane准入
    participant A as 身份与盘前风控
    participant M as 撮合与资金预占
    participant P as PostgreSQL
    participant K as Outbox / Kafka
    participant W as 有围栏交割Worker
    participant Q as 查询与对账
    C->>G: clientOrderId + 限价委托
    G->>A: Lane内启动业务事务
    A->>P: 核对历史参数 / 锁风险档案 / 校验行情
    A->>M: 批准的受控委托
    M->>P: 同事务写订单 / 预占 / 成交 / 在途 / Outbox
    P-->>C: 已受理或成交结果
    P->>K: 发布 SPOT_DVP_REQUESTED
    K->>W: 成交通知 可重复
    W->>P: 校验Epoch / 锁交割记录 / Inbox去重
    W->>P: UUID顺序锁四账户 / 双资产分录 / SETTLED / Outbox
    Note over W,P: 任一写入失败整体回滚，提交前再次校验围栏
    P-->>Q: 已提交的账本与交割事实
    Q-->>C: 订单状态 + 成交明细 + 交割状态
    Q->>P: 差异时冻结并形成调查证据
```

### 3.2 部分成交、价差释放、撤单与交割的数字例子

以下均为模拟，忽略手续费，与现有无费率接线的现货模型一致。买方有 1,000 USDT，买入 2 个单位，限价 100；卖方先提供 0.5 个单位，成交价 90。

| 时点 | 买方总余额 | 委托预占 | 成交在途 | 可用 | 原因 |
|---|---:|---:|---:|---:|---|
| 初始 | 1,000 | 0 | 0 | 1,000 | 模拟期初余额 |
| 受理买单 | 1,000 | 200 | 0 | 800 | 2 × 100 占用 |
| 成交 0.5 @ 90 | 1,000 | 150 | 45 | 805 | 50 的限价占用拆成 45 在途与 5 价差释放 |
| 撤销余量 1.5 | 1,000 | 0 | 45 | 955 | 只释放尚未成交的 150 |
| 该笔交割完成 | 955 | 0 | 0 | 955 | USDT 实际扣 45，同时获得基础资产 0.5 |

卖方也要把已成交的 0.5 基础资产转在途，待同一个交割事务扣除。两种资产分别守恒，不能把“买方获得资产”和“卖方获得 USDT”分成两个无保护的异步余额更新。若 Kafka 暂不可用，买方 45 在途及成交事实仍留在数据库，恢复后继续原成交交割。

## 4. 十四个业务域的输入、状态、失败和恢复

### 4.1 用户中心、IAM、KYC 与 API 权限

**输入/输出。** 输入身份材料、登录/设备信息、受益所有人、地区、产品申请和 API Key 请求；输出内部稳定 `userId`、KYC 版本、账户状态、授权范围和审计事件。用户资料、认证凭据、法律主体、交易账户不是同一张万能表。

用户状态可为 `ACTIVE / SUSPENDED / CLOSED`，身份状态独立为 `PENDING / VERIFIED / REJECTED`。当前 `TradingLifecycleService` 已持久化这两个维度，受控委托只允许 `ACTIVE + VERIFIED`；实验审核接口写入的状态不等于已连接真实 KYC 服务。

目标 IAM 用短期会话、MFA/Passkey、设备和异常登录检测；API Key 将 `read / trade / transfer / withdraw` 分开授权，设置 IP 范围、到期时间和撤销版本。交易 HMAC 应绑定方法、路径、规范请求内容、时间戳和 nonce；服务端验证时窗与签名后，还要原子占用 nonce。HMAC 证明请求持有 Key，不证明用户已获某产品或提现权限。

`TradingApiSecurity` 实验能验证 HMAC、IP、Scope、时间窗口、nonce 防重与固定窗口限流；内存 nonce/计数不能提供跨实例唯一性。生产目标是分布式限频、持久/共享防重窗口、密钥托管和即时撤权；不能把这个模型画成所有 HTTP 请求已经通过的安全过滤器。

**失败/恢复。** KYC 上游超时保持待审；同审核编号重复回调幂等；已批准回调不能覆盖更新的拒绝决定。撤权后接入层与下游核对授权版本；已成交资金义务继续结算，是否停止提现由独立合规/资金冻结状态表达。客服不能仅凭工单跳过 MFA 或直接改余额。

**观测。** 登录异常、KYC 待办年龄、授权拒绝、nonce 冲突、Key 撤销传播时间、账户接管案件；标签避免记录身份证、完整地址和密钥。

### 4.2 合规风控、交易准入与市场监察

合规回答“谁在什么地区可使用什么产品、哪些资金应调查”；账户风险回答“这笔风险是否在预算内”；市场监察回答“哪些交易模式值得调查”。三者共享证据，拥有不同的决策权限。

当前盘前风控持有交易开关、单笔/日批准名义金额、价格偏离阈值，在风险档案行锁内计算当日累计。日额度采用“批准即计入、自然日内不释放”的保守实验口径；不能把它称为完整多资产实时敞口。重复订单复用不可变决定，不能因稍后余额增加让原拒绝单变成功。

目标合规链路在开户、充提、转账和持仓变化等触点生成筛查任务，带名单/模型版本、证据和人工结论。规则命中先进入 `ALERT → TRIAGED → INVESTIGATING → CLOSED/ESCALATED`，冻结和可疑交易报告由获得授权的工作流执行。FATF 资料描述了客户尽调、记录保存、可疑交易报告及转账双方信息的安全传输要求；具体落地取决于适用法域，本文不据此指定某国家的法律结论。[FATF 虚拟资产官方说明](https://www.fatf-gafi.org/en/topics/virtual-assets.html)

`MarketSurveillanceEngine` 对自成交、快撤、Layering、高撤单率和滑点产生调查信号。生产调查还需关联账户/受益所有人、盘口上下文、设备、订单寿命与案件证据，不能凭单一撤单率自动认定违法或罚没资金。

**失败/恢复与指标。** 名单或风险配置过期时按动作分级：阻止新增风险，保留撤单、减仓、查询和义务结算；系统级 Kill Switch 必须明确作用范围。观测盘前拒绝原因、准入尾延迟、名单新鲜度、告警积压、人工结案时长和误报率，恢复后按原事件编号补筛。

### 4.3 账户体系、资产权威账本与内部划转

产品需要至少区分用户资金账户、现货交易账户、杠杆借贷账户、合约风险账户、手续费/返佣账户及托管控制账户。账户划分是记账与风险边界，不是要求每类独立建库。用户中心可以统一展示资产，但只有指定账本负责资金变化。

当前 `AccountService` 创建 `account` 并保留期初余额，`TradingLifecycleService` 创建 `TRADING` 类型账户；V8 添加 `reserved_balance`、`pending_debit` 和 `financial_hold`。现货不变量为：

```text
available = balance - reserved_balance - pending_debit >= 0
委托 initial_amount = held + pending + settled + released
每条分桶审计 available_delta + reserved_delta + pending_delta = balance_delta
每笔同资产总账 借方总额 = 贷方总额
期初余额 + 不可变分录净额 = 当前余额
```

金额使用 `BigDecimal` / `NUMERIC`；链的原子单位使用整数。资产精度、记账精度、展示精度和费率舍入规则各自固化，不允许数据库静默舍入用户输入。`spot_fund_journal` 记录可用/预占/在途变动，总账记录资产转移，两者用途不同，不能混加成两份用户资产。

**资金账户↔交易/合约账户目标协议。** 输入 `transferId, userId, asset, sourceAccount, targetAccount, amount, riskVersion`。同库内锁定账户、验证源可划转额与目标权限，写两腿不可变分录、更新两边余额、完成划转状态和 Outbox，整体提交。目标合约域重新计算转出后的权益/IM/MM，不能把未实现盈利或已占用保证金直接当可提现现金。现有通用结算基座可作为不变量参考，但本仓库没有完整资金账户到合约 lab 的产品划转接线，不能让两套表直接同步余额。

若未来拆库，划转协调者先在源域预留、生成稳定划转凭证，目标域按凭证幂等入账，再确认源域结转；中间状态对用户显示“划转中”。必须证明目标未入账才允许释放源预留，不能用超时推断失败。该协议的清算控制账户、资金占用与补偿路径需另立设计与测试。

**失败/恢复与指标。** 同一划转号不同载荷拒绝，余额不足记录明确拒绝，响应丢失查询原业务号；差异触发冻结，纠错用独立补偿单。观测负可用次数、未决划转年龄、账本差异、跨资产错误和冻结账户数量。

### 4.4 充值、链确认与重组

**输入/输出。** 输入链、网络、资产合约、交易哈希、事件位置、区块高度/哈希、收款地址与最小单位金额；输出可追踪的充值记录和唯一账本入账凭证。地址归属、资产白名单、Memo/Tag、最小金额、重复事件与异常 Token 都应先核对。

目标状态为 `DETECTED → CONFIRMING → CREDIT_READY → CREDITED`，另有 `REORGED / REVIEW / ADJUSTMENT_REQUIRED`。链扫描游标记录高度与 canonical block hash；回扫一段重叠窗口并按业务键去重，不能只保存最高高度。事件键随链协议定义：EVM 可用网络+交易哈希+日志序号，UTXO 可用网络+交易哈希+输出序号；不要把某链的 key 格式当通用协议。

确认策略按链、资产、金额、节点分歧和最终性定义版本化。以太坊 PoS 的最终性来自共识检查点，不能简单等同任意固定确认数；未最终确认的头部仍可能出现重组。[Ethereum PoS 官方说明](https://ethereum.org/en/developers/docs/consensus-mechanisms/pos/)

```mermaid
sequenceDiagram
    participant N as 节点与索引器 目标
    participant D as 充值工作流
    participant L as 权威账本 目标
    participant H as 调查与授权调整
    N->>D: 发现唯一转账事件 + blockHash
    D->>D: 核对地址 / 资产 / 金额 / 合规
    N->>D: canonical确认与最终性证据
    D->>L: 同充值业务键原子入账
    L-->>D: CREDITED + journalId
    N->>D: 重组移除原canonical事件
    alt 尚未入账
        D->>D: REORGED 不产生用户余额
    else 已入账
        D->>H: ADJUSTMENT_REQUIRED 保留历史
        H->>L: 获批后另建调整分录并关联原充值
    end
```

`DigitalAssetWorkflow` 已用内存模型验证充值去重、确认门槛、入账前重组与入账后调整状态，但没有 RPC 扫描和真实账本接口。若已入账的资金被用于交易，处理范围可能扩散到负权益/风险冻结，不应删除历史充值来伪造“从未发生”。后续补偿必须保持用户负债和损失来源可追溯。

**指标。** 扫描高度/最终高度滞后、充值等待年龄、节点分歧、重组深度、重复率、入账延迟、无法识别地址和待调整金额；确认延迟与账本处理延迟分别统计。

### 4.5 行情数据源、指数、标记价、盘口与成交流水

行情至少有四种事实：外部参考 Feed；本市场盘口增量/快照；真实成交序列；衍生的指数与标记价。最近成交价容易受低流动性或单笔交易影响，不能自动冒充指数、标记价或到期结算价。官方衍生品接口也分别提供 `markPrice`、`indexPrice`、资金费率和下一资金费时间等字段。[Binance 标记价接口](https://developers.binance.com/docs/derivatives/usds-margined-futures/market-data/rest-api/Mark-Price)

**外部源目标设计。** 每源记录 `sourceId, symbol, sequence, eventTime, receivedAt`，先检查重复、乱序、缺口和时钟偏差，再判定健康。缺口后标为 `STALE`，获取快照并衔接连续增量后才能恢复；慢消费者可合并“最新报价”，不可合并成交、订单和账本事件。`MarketDataReliability` 的内存实验覆盖此类语义，但不是已接通真实多播或交易所 Feed。

**指数/标记价目标设计。** 指数输入包含成分源价格、权重、异常值阈值与降级规则；剔除缺失、陈旧或分歧源后校验有效源数量。标记价再按产品条款结合指数与基差/资金费因素。输出必须带计算版本、成分来源和时间。示例：三源 100、100.1、130，第三源异常时按已批准规则排除，不能临时凭感觉调权。这里的数值与公式选择是模拟设计，不声称代码已实现某交易所指数。

**盘口和回报。** 撮合事实生成公共深度/成交分发和私有用户回报，两者权限不同。客户端先取带序号的快照，再应用连续增量；发现缺口重新同步。成交按 `tradeId` 去重，用户订单累计数量要满足 `original = executed + remaining + canceled` 的产品定义；不能以收到了多少 WebSocket 消息计算最终持仓。Binance 官方现货文档将订单执行类型与订单状态分别表达，可作为事件字段分离的协议参考。[Binance 现货用户数据流](https://github.com/binance/binance-spot-api-docs/blob/master/user-data-stream.md)

当前现货的 `market_reference_price` 是手工/实验发布的参考价，较旧 `observedAt` 不可覆盖新值；受控下单检查 30 秒新鲜度。当前合约 lab 则对注入标记价检查 5 秒新鲜度，二者不是同一个价格源 SLA。

**失败/恢复与指标。** 指数有效源不足时停新增风险并按批准方案处理既有风险；行情恢复后不能补发“当前价”覆盖过去周期。监测源年龄、缺口数、重同步时间、分歧基点、指数成分数、慢消费者丢弃、私有回报延迟及盘口序号覆盖。

### 4.6 现货委托、成交、部分成交、撤单与交割

**输入/输出。** 委托带稳定客户订单号、用户、交易对、方向、订单类型、价格、数量和产品版本；输出盘前决定、订单状态、零到多笔成交，以及每笔交割状态。当前真实资金闭环走 `POST /api/trading/orders` 受控入口；不能把未资金化撮合实验接口当成用户资金入口。

当前持久化撮合验证价格时间优先、Maker 价、自成交保护、订单业务幂等与拥有者撤单。委托/撤单在同一交易对顺序边界内竞争，谁先到达确定顺序点谁先生效。撤单请求到达时可能已多成交一部分；正确响应应包含已成交量和实际撤销量，不能承诺撤掉网络发送时看到的全部余量。

当前订单状态主干是 `OPEN → PARTIALLY_FILLED → FILLED`，或由可撤状态进入 `CANCELED`；`REJECTED` 表达明确拒绝。订单可从 OPEN 直接全部成交，状态并不要求经过每个中间节点。订单终态不意味着此前每笔成交都已交割。每笔成交只创建一份 `spot_delivery`，V8 的 `PENDING → SETTLED` 是独立交割状态，终态事实受数据库保护。

IOC、FOK、GTD、Post-only、STP 的更完整语义已有 `OrderPolicyEngine` 纯模型：IOC 剩余取消、FOK 全量检查、Post-only 避免立即吃单、STP 按策略处理。它们尚未全部集成到现货数据库撮合，不应在页面把模型中的所有订单类型当成受控现货接口已经提供的能力。

**并发/失败。** 跨交易对共享同一资产预算仍须在数据库账户行锁下保护；单交易对排队不能防止 BTC-USDT 和 ETH-USDT 同时花同一 USDT。若最后一条 Outbox 写失败，订单、成交、预算均回滚。若响应在提交后丢失，原 `clientOrderId` 查询/重放返回原结果；换新号重试可能产生第二份委托。

**指标。** 受理/拒绝/超时、Lane 深度、撮合及账户锁等待、部分成交比例、撤单竞态、在途金额与最老年龄、交割完成延迟。当前测试证明的是指定并发和故障场景，不从测试运行时间外推生产 TPS。

### 4.7 杠杆现货与借贷：尚待实现的资产负债链

杠杆现货仍交割真实基础/计价资产，但用户一侧增加借款负债和利息；这与期货仓位风险不同。本仓库尚无完整借贷模块，本节为目标设计。

**主路径。** `额度审批 → 借贷资金池预留 → 发放本金 → 现货预占与成交 → 持续计息/风险监测 → 主动还款或强制卖出 → 偿还利息与本金 → 释放担保品`。借款记录至少保存借款资产、原子单位本金、计息规则/利率版本、起息时间、到期、已计/已付利息和抵押域。借款发放同时增加用户资产及借贷负债，不能只增加可用余额。

模拟：用户自有 100 USDT，借入 200 USDT 后资产现金 300、负债 200，权益仍是 100，手续费与利息另计。以 300 买入资产后，风险按担保品折扣价值与本息负债计算；显示资产总额 300 不能误称净资产 300。

**业务键与事件。** 发放用 `loanId`，计息用 `loanId + accrualPeriod + ruleVersion`，还款用 `repaymentId`；利息跨期切分和舍入残差必须可复算。还款顺序、是否支持自动借还、提前还款、利率变化和坏账计提是产品规则，不能由技术层临时决定。

**失败/恢复。** 自动借款和现货委托若同库，应同事务预留预算与记录借贷意图；异步发放未决时订单不可先使用未确认借款。强制卖出后先按真实成交收入结算本息，深度不足和链暂停可能产生坏账，需独立损失处理。监测资金池利用率、借款集中度、逾期、利息补算差异、抵押折扣及强平流动性。

### 4.8 交割期货、永续、资金费、日结与到期

现货交割的是资产；合约交易改变仓位和保证金义务。以下为线性合约的说明，反向、期权、多币种抵押不能直接套用同一公式。

| 维度 | 交割期货目标设计 | 永续目标设计 | 当前代码证据 |
|---|---|---|---|
| 存续期 | 有到期日与最后交易时间 | 通常无固定到期日，仍可能依规则终止 | lab 没有产品到期状态机 |
| 价格锚 | 到期结算价格/交付规则 | 指数、标记价和资金费机制 | 标记价由可信实验输入 |
| 周期资金处理 | 按条款日盯市/变动保证金或其他周期结算 | 资金费按产品周期发生，日结是否重置另由条款定义 | lab 有周期资金费快照与幂等记账 |
| 最终退出 | 到期现金结算或实物交付，不能一律叫交币 | 主动平仓、强平或合约终止 | lab 有 Reduce-only 的模拟执行与已实现盈亏 |

CME 说明其期货有公开的每日结算价与每日盯市处理；具体结算方法由合约规格/规则决定。该机制不能自动推广成所有加密合约都相同。[CME 每日盯市说明](https://www.cmegroup.com/education/courses/introduction-to-futures/mark-to-market.html)

**模拟线性公式。** 仓位带符号 `q`，多头为正：未实现盈亏 `q × (mark − entry)`；按执行价平仓的已实现盈亏 `closedSignedQty × (execution − entry)`；某周期正资金费率下账户现金变化可写为 `−q_snapshot × mark_snapshot × rate_snapshot`。例如多头 2、标记价 100、周期费率 0.01%，该周期支付 0.02；这只是量纲与方向示例，不是任一产品的收费频率。

当前 `DerivativesLabService.captureFunding` 固化账户、交易对、逻辑周期、净仓位、标记价、费率和账户版本；`applyFunding` 用业务周期去重，消息号只处理投递去重。周期后平仓不能改变已经发生的资金费；相同周期不同费率/标记价冲突必须复核。模拟结算池是实验对手方，不是保险基金，也没有证明全市场多空资金费净额为零。

目标真实周期需要事件水位、历史仓位/持仓区间、资金费计量规则、缺失价格降级、分区完整性和关账状态。不能拿“现在的仓位”补算历史资金费。到期流程需提前公布 `PRE_CLOSE → REDUCE_ONLY → TRADING_STOPPED → PRICE_FINALIZED → OBLIGATIONS_CALCULATED → SETTLED → RECONCILED`；价格订正按条款生成新调整批次，不覆盖原快照。

```mermaid
sequenceDiagram
    participant T as 周期调度 目标
    participant P as 历史仓位与价格水位 目标
    participant R as 周期计算
    participant L as 合约账本
    participant A as 关账与对账 目标
    T->>P: cycleId + 截止时间 + 产品版本
    P-->>T: 所有分区已越过截止水位或明确缺失
    T->>R: 固化仓位 / 费率 / 价格 / 规则摘要
    R->>L: businessKey=账户+产品+周期+种类
    L->>L: 双腿分录 / 余额 / Inbox / Outbox同事务
    L-->>A: 已提交结果与完整性计数
    A->>A: 检查漏户 / 重复 / 净额 / 舍入残差
    Note over T,A: 当前lab仅覆盖注入周期快照及幂等记账，不覆盖全市场水位关账
```

**失败/恢复与指标。** 任一周期计算中断可按原快照重跑；新业务号不得重复收费。观测周期快照覆盖、资金费金额与方向、执行延迟、负权益、到期未决仓位和价格订正批次。

### 4.9 保证金、组合风险、平仓、强平、保险与 ADL

**权益与预算。** 钱包余额、未实现盈亏、抵押折扣、已发生未结费用共同决定风险权益；开仓初始保证金 IM 与维持保证金 MM 用途不同。全仓在明确风险域内共享权益，逐仓限制特定仓位的隔离担保品，不能跨用户互相支撑。组合保证金需要场景损失、相关性、集中度、流动性附加、抵押品相关性和压力测试，不能把几个仓位盈亏简单相抵就命名为组合风险引擎。

当前数据库合约 lab 为每账户一个净仓位、固定 MM 比例 0.005；标记价最大年龄 5 秒。`DerivativeRiskEngine` 另有全仓/逐仓、阶梯 IM/MM、部分减仓和保险/ADL 瀑布的纯计算实验。这两份代码是不同层级的证据，前者的持久化不意味着后者的全部风险能力已接入。

**主动平仓。** `Reduce-only` 执行时重新检查仓位方向，执行量不超过当前绝对仓位，超出量取消。两个并发平仓请求不能分别依据旧仓位反向开仓。当前 lab 用可信模拟成交价计算已实现盈亏；没有实际挂单、排队、滑点和手续费。

**强平目标状态机。** 标记价触发只是候选，执行前要重新读账户版本、保证金、当前仓位与有效围栏；补充保证金、撤单或其他成交都可能使候选失效。准入后隔离新增风险、撤增仓委托、分步 Reduce-only、逐次按实际成交重算。强平不能保证总在破产价成交，市场深度不足会留下损失。

```mermaid
flowchart TD
    M[标记价更新 / 资金费 / 抵押变化] --> R[重算权益与MM]
    R -->|未触线| SAFE[继续监测]
    R -->|触线| C[生成候选与账户版本]
    C --> V[执行时重验版本 / 标记价 / Epoch]
    V -->|已恢复安全或过期| DROP[丢弃候选并重新评估]
    V -->|仍危险| ISOLATE[隔离新增风险 / 撤增仓单]
    ISOLATE --> REDUCE[分步减仓并取得真实成交 目标]
    REDUCE --> RECHECK[按实际仓位和资金重算]
    RECHECK -->|风险降低| DONE[退出强平或继续监测]
    RECHECK -->|剩余穿仓损失| INS[保险基金按规则承担 目标]
    INS -->|不足且规则允许| ADL[ADL分配与对手方通知 目标]
    ADL --> LEDGER[持久化分录 / 审计 / 对账 目标]
```

**损失边界。** 用户已发生的负权益不能因余额不足而拒记，从而隐藏穿仓。保险基金是独立资金池和制度，不是可无限透支的平衡账户。模拟损失 100、可用保险 60 时，剩余 40 才进入明确条款下的 ADL/其他损失分担；ADL 排名、可减数量、执行价格、通知与申诉需版本化，不能把计算排名即称为已经完成减仓。不同产品可能没有 ADL，应以各自规则为准。

**指标。** 风险重算年龄、候选失效比例、强平排队、可成交深度、强平滑点、未处置负权益、保险覆盖和 ADL 累计影响；这些是目标观测清单，不表示现有仪表盘全有。

### 4.10 撮合顺序、恢复与扩容

当前现货用 PostgreSQL 交易对锁/持久化订单和成交，应用侧有界 Lane 控制排队；它不是微秒级内存撮合集群。撮合瓶颈应从同交易对串行区、数据库锁等待和账户热点证据判断，不能只靠增加 Java 线程。

**顺序定义。** 每交易对以引擎接受的确定序号排序，网络发送时间、客户端时钟、WebSocket 到达次序不能裁决同价优先权。订单和撤单共享同一个顺序点；重放需要相同产品/风险配置版本、相同业务键和相同确定性计算。原子成交不应通过数据库 `SKIP LOCKED` 跳过更早 Maker 来提高表面吞吐。

**目标恢复协议。** 写入耐久命令日志后推进状态，快照保存最后应用序号、产品版本和摘要；恢复时验证快照，从下一序号连续重放，核对成交/盘口摘要，缺口即停。新主获得更高 Epoch，数据面在日志追加/资金提交处拒绝旧 Epoch。只在控制面标记“主节点已切换”不足以隔离暂停后复活的进程。

`MatchingRecoveryLog` 用内存顺序日志、快照摘要、业务指纹、连续性和 Epoch 验证以上算法语义，但没有磁盘刷写、复制协议、共识选主或热备部署。实际现货崩溃恢复依靠 PostgreSQL 已提交事实，不能把纯模型的快照机制写成现有生产撮合的恢复方式。

```mermaid
sequenceDiagram
    participant G as 接入顺序器 目标
    participant L as 耐久命令日志 目标
    participant A as 活跃撮合 epoch=7
    participant S as 快照存储 目标
    participant B as 接管撮合 epoch=8
    G->>L: command seq=101 + 产品版本
    L->>A: 已耐久命令
    A->>S: snapshot(seq=101, digest)
    G->>L: command seq=102
    A--xL: 故障
    B->>S: 验证快照摘要
    B->>L: 连续重放102及后续
    B->>B: 核对盘口与成交摘要
    A->>L: 旧epoch=7迟到写
    L-->>A: 拒绝旧主
    Note over L,B: 本仓库MatchingRecoveryLog只验证内存算法，图中的耐久与选主为目标
```

**扩容。** 先按交易对分片，一个热点交易对不能简单切成两个不协调的簿。迁移用停接新单/排空水位、快照和日志接续、Epoch 切换、客户端序号连续；共享资金风险仍要跨交易对保护。读盘口、公共行情和分析可独立扩容，最终资金写入不能靠缓存副本决定。目标指标包括序列缺口、重放时间、快照年龄、旧主拒绝、迁移冻结时间、队列年龄及 p99/p999；必须带机器、负载、数据分布和故障条件才可比较。

### 4.11 清算、结算、交割与查询投影

这些词必须在本系统上下文中明确，而不是混用一个“结算成功”。

| 阶段 | 输入与责任 | 输出事实 | 失败时保留什么 |
|---|---|---|---|
| 撮合 | 确定价格、数量与双方订单 | 不可变成交 `tradeId` | 已提交成交不能因下游超时消失 |
| 清算 Clearing | 确认双方应收应付、费用、净额/逐笔义务、保证金与风险 | 清算义务及规则快照 | 保留原成交，义务计算可依原规则重跑 |
| 结算 Settlement | 按义务最终更新资金或仓位权利 | 平衡分录、余额与终态 | 未提交整体回滚；已提交只允许独立冲正 |
| 交割 Delivery | 完成产品约定的资产/现金交付 | 现货双资产交付或到期履约结果 | 不承诺另一资产腿稍后“总会到” |
| 投影与回报 | 从已提交事实构建用户查询/报表 | 可重建视图与回报 | 显示延迟/未知，不反写权威事实 |

当前 `SpotDeliveryService` 把实验现货每笔成交的两种资产放在同一数据库事务内交割，属于本实验的 DVP 式原子交付；没有中央对手方清算所的会员净额、违约管理或实物交付体系。`SettlementService` 是另一通用单资产资金结算基座，不能因为两个类都有 settle 就把它们算成同一笔现货的两次扣款。

Worker 首先验证分片与围栏、锁交割行、写 Inbox，四账户去重并按确定 UUID 顺序加锁，校验资产与冻结，再写两资产账本、余额、预占/在途、交割状态和 Outbox；提交前仍要验证围栏。重复 messageId 绑定另一 tradeId 是冲突，不能返回成功。不同成交可乱序交割，每笔只能消耗自己的在途预算。

**对账修复边界。** `TradeReliabilityService` / `ReconciliationService` 可检测权威成交、派生投影、结算与账本差异；修复派生投影不等于可改权威成交和历史分录。历史 `SUCCESS`/`SETTLED` 不覆写失败，退款/冲正使用新补偿号及反向分录。

### 4.12 托管、热冷钱包、提现与签名链状态

托管处理链上私钥与资产控制，用户账本处理平台对用户的负债。一个链地址可能托管多用户资产，一个用户资产也可能分布多链多地址。链上余额、用户余额和财务总账之间必须有映射与独立对账，不能互相直接覆盖。

**目标提现主路径。** `REQUESTED → SCREENING → RESERVED → APPROVED → SIGNING → BROADCAST → CONFIRMING → COMPLETED`，另有 `REJECTED / UNKNOWN / REVIEW`。输入提现业务号、资产/网络、目标地址/Memo、净额与费率、用户确认；输出审批摘要、签名意图、交易哈希历史、链收据、账本凭证。批准范围绑定用户、链、资产、目标、金额、费用上限、期限与唯一任务号，不能签一个可被替换任意内容的“已审核”标志。

交易所应用只接收签名结果，生产目标由隔离签名器/HSM/MPC 核对独立策略、预算、审批和有效 Epoch；热钱包限定余额和速度，冷钱包补给需双人复核、独立审批、地址白名单及演练。冷转热也是公司资产转移，不能记成用户充值或收入。签名服务不应在数据库资金锁持有期间被同步远程调用：先提交稳定意图与预占，随后按同一意图调用，再持久化可核验结果。

```mermaid
sequenceDiagram
    participant U as 用户
    participant W as 提现协调者 目标
    participant L as 账本与预占 目标
    participant S as 隔离签名器 目标
    participant N as 节点与独立观察源 目标
    U->>W: withdrawalId + 已确认提现内容
    W->>L: 原子预占本金与费用 / 固定意图摘要
    W->>S: 相同任务号 / 内容摘要 / 审批 / Epoch
    S-->>W: 已签结果或超时
    alt 结果未知
        W->>W: UNKNOWN 保留预占
        W->>S: 查询原签名任务
        W->>N: 查询原意图的链状态
    else 已取得签名
        W->>N: 广播相同已签交易
    end
    N-->>W: 最终收据与实际费用
    W->>L: 原子最终销账 / 释放余费 / COMPLETED
    Note over W,N: 链哈希可因合法替换变化，业务提现身份不变化
```

账户模型链的 nonce 按发送地址分配并持久化，在 Epoch 下拒绝旧 Worker；手续费替换沿用相同业务意图和 nonce，保留全部哈希。UTXO 链则锁定输入并追踪替换/冲突，不套用 nonce。RPC “未查到”、签名超时、广播超时均不能证明未执行；若业务尚不确定，资金保持未决。最终失败时按真实网络费结算，剩余解冻规则要能证明不存在第二次成功支付。

`DigitalAssetWorkflow` 仅在内存中表达 UNKNOWN、nonce 围栏与替换链；`chain-execution` PAPER 另以 H2 验证离线合成执行。READ_ONLY 与 Node 工作台虽可查询真实网络或无签名模拟，仍没有签名/广播执行。它们不能作为“平台热冷钱包已上线”的证据。

**指标。** 签名拒绝、审批超时、未决金额/年龄、nonce gap、替换次数、热钱包缓冲、链拥堵、确认滞后与托管差异；对外回报把“已广播”和“已完成”分开。

### 4.13 费用返佣、财务对账与数据平台

**手续费与返佣。** 成交时固化 Maker/Taker、VIP 等级、费率版本、计费资产、活动/返佣规则和精度；费用按真实成交量计算，撤掉余量不收成交费。负 Maker 费意味着平台给用户返佣，须有明确费用账户对手腿与预算。`FeeEngine` 纯模型验证负费率、一次舍入和按原金额冲正；当前受控现货资金闭环尚未接入完整 Maker/Taker/VIP 费率。`FeeAggregationService` 聚合通用费用分片，不等于已建立税务、经纪商和联盟分润平台。

**财务闭合。** 每种资产先核对总用户负债、平台自有资金、待付费用、借贷本息、托管链余额、链上未决、第三方托管/银行在途。多币种估值再使用独立快照与会计口径，不用价格波动掩盖原币差异。至少分开四条对账：订单/成交完整性；成交/交割义务；余额/分桶/总账；链上/托管/公司控制账。差异单持有来源、截止水位、原币金额、责任人和处置凭证，冻结后调查，审批后冲正或合法重分类。

**数据平台目标拓扑。** 业务事务写 Outbox 或数据库 WAL 经 CDC 进入 Kafka，按域形成原始事实层；流任务给监控、监察和实时指标，批任务按完整截止水位生成财务/经营结果。选用 Debezium 时，Outbox Router 可按聚合键路由事件，事件 ID 仍需用于下游去重；工具本身不承诺端到端资金“只执行一次”。[Debezium Outbox 官方说明](https://debezium.io/documentation/reference/stable/transformations/outbox-event-router.html)

```mermaid
flowchart LR
    P[(业务PostgreSQL 权威资金事实)] --> O[现有应用Outbox Publisher]
    P -.备选CDC接法 目标.-> C[WAL / Debezium 目标]
    O --> K[Kafka领域事件]
    C --> K
    K --> RAW[原始事件层 / Schema与血缘 目标]
    RAW --> STREAM[流处理 / 事件时间 / 水位 目标]
    RAW --> BATCH[批处理 / 截止水位 / 关账 目标]
    STREAM --> LIVE[监控 / 监察 / 实时经营 目标]
    BATCH --> FIN[财务 / 风险 / 报表 目标]
    DQ[质量：唯一性 / 完整性 / 平衡 / 新鲜度] --> STREAM
    DQ --> BATCH
    FIN --> CASE[差异调查与获批业务补偿]
    CASE -.经过业务事务入口.-> P
```

“现有 Publisher”与“未来 CDC”是两种接法；若并行迁移，必须按同一 eventId 去重并定义切换水位，不能把两路都统计为新成交。数据仓库不能反向直接更新用户余额。流任务故障由 checkpoint、偏移和幂等写出恢复，但账本资金效果仍由业务数据库事务约束。

**时间和口径。** 同时保留 `occurredAt / committedAt / receivedAt / processedAt`、交易日、时区、来源分区与序号。成交额说明是否双边计数；活跃用户说明按登录/下单/成交哪种动作；资产证明说明资产/负债范围和截止点。事件时间水位用于表达乱序情况下的进度，迟到事件通过补算/订正流处理，不能简单丢弃后声称财务已完整。[Apache Flink 水位官方说明](https://nightlies.apache.org/flink/flink-docs-stable/docs/dev/datastream/event-time/generating_watermarks/)

**质量、权限与保留。** 检查 eventId 唯一、分区连续、源表/落地数量一致、借贷平衡、币种精度、维度版本和延迟；重放使用独立 jobId，不重复触发客服短信/支付等外部副作用。PII、交易、钱包地址、财务明细分级授权、脱敏、访问审计；保留期限由法域、产品与证据需求确定，并区分可删除身份材料和必须依法保留的金融记录。本文不虚构统一保留年限。当前仓库没有完整 CDC/Flink/湖仓部署，此图是设计。

### 4.14 运营、客服审计、上下市、SRE、容灾与安全治理

**产品运营与参数发布。** 产品主数据管理资产、网络、交易对、精度、最小名义金额、费率、保证金阶梯、交易时段、确认策略和限频。发布生成不可变 `configVersion`，经历草案、复核、模拟回放、预发布、生效和审计；新请求带版本，撮合与风险使用一致快照。重大风险参数提高前要分析既有持仓影响，不能以 UI 修改即瞬时覆盖全部历史决定。

上市主路径为资产/法律/技术审查、链与托管验收、市场与风险参数、演练、公告、开放充值/交易/提现的分步开关。下市则公告、限制开仓/挂单、受控撤单或减仓、停止交易、确定结算/兑付规则、处理充提窗口、存量账本对账和只读历史。不能直接删除 symbol 或清空订单表来完成下市。

**客服工作流。** 工单关联用户、订单/成交/充值/提现业务号及时间窗口，读取脱敏证据；只有获授权流程能冻结/解冻、返费或补偿。状态为 `OPEN → INVESTIGATING → APPROVED_ACTION → EXECUTED → CLOSED`，执行与复核分离，客服文本不能成为调账指令。客户看到的“订单未显示”“已成交未交割”“链上未确认”要分别解释，提供业务事实时间，不从页面缓存推断丢钱。

**SRE 与容量。** 将登录、下单受理、撤单、行情新鲜度、交割、查询、充提拆成独立 SLI；错误预算消耗后按范围停止新增风险，保留撤单、减仓、对账和状态查询。限流/排队有固定容量与截止时间，数据库连接、线程、Kafka 消费与热账户串行能力一起测；不能把 429 当成功，也不能让重试风暴扩大未决资金。

**容灾恢复。** PostgreSQL 备份/PITR、Kafka 保留、订单事实、Outbox/Inbox、租约/Epoch、产品版本、签名意图和链扫描游标都在恢复清单内。恢复先隔离写入和签名，再确认权威数据库时间点、重放未完成 Outbox、重扫链区块、核对未决交易和金融总额，最后逐步开放。Kafka offset 不能证明金融事务已提交；恢复了数据库也不能重复广播外部支付。数据库和真实签名系统不能分别回退到不相容的时间点。

RTO/RPO 是目标，只有异地/隔离环境恢复、实测缺口、完整性与资金对账证据才是验收。已有 `SpotDeliveryKafkaIntegrationTest.backupRestoresIntoNewDatabaseWithIdenticalFinancialFacts` 覆盖指定实验数据库备份恢复，不等于验证完整跨地域、真实钱包和所有服务的灾备切换。

**安全与治理。** 最小权限、生产/实验身份隔离、依赖与制品来源、密钥轮换、签名审批、审计不可篡改、漏洞响应和发布回退共同组成控制面。配置回退不能撤回已发生金融事实；应用回退需校验数据库 schema 兼容。已有发布门禁与恢复手册用于当前实验站点；后续交易功能上线仍需真实外部依赖、权限和失败验收。

## 5. 跨域接口与事件合同

以下事件目录用于统一设计；只有“当前证据”列给出对应代码事件的项可称为已有实现。逻辑名字不自动成为现有 Kafka topic 或 HTTP 接口。

| 边界 | 业务键 / 关键载荷 | 成功确认点 | 失败与补偿 | 当前证据 |
|---|---|---|---|---|
| KYC→准入 | userId、审核编号、状态、版本、生效时间 | 审核决定与审计提交 | 原编号重放；旧回调不可覆盖新决定 | 用户/KYC 状态持久化；外部回调协议是目标 |
| 行情→风控 | source、symbol、序号、价格、事件/接收时间、配置版本 | 完整性与新鲜度校验通过 | STALE/GAP 后重同步 | 现货参考价；exchange 内存完整性模型 |
| 客户→委托 | userId+clientOrderId、完整请求、产品版本 | 盘前决定及订单事务提交 | 同键冲突拒绝；未知查询原键 | `TradingLifecycleService` |
| 撮合→资金 | tradeId、双方订单、资产、数量、价款 | 成交+预占/在途+交割计划+Outbox 提交 | 任一步失败整体回滚 | `MATCHING_TRADE_EXECUTED` / `SPOT_DVP_REQUESTED` |
| Kafka→交割 | messageId+tradeId；实际义务从数据库读 | 双资产账本及 `SETTLED` 事务提交 | 同消息不同成交拒绝；旧 Epoch 拒写 | `SettlementListener` / `SpotDeliveryService` |
| 撤单→预算释放 | orderId、用户、确定顺序 | 订单取消与剩余 held 释放同事务 | 不碰 pending；重放不重复释放 | `MATCHING_ORDER_CANCELED` / `SPOT_RESERVATION_RELEASED` |
| 交割→查询/对账 | tradeId、交割终态、journal refs | 查询读取已提交事实 | 派生视图可重建，账本不覆盖 | `SPOT_DVP_SETTLED` |
| 周期→资金费 | account+symbol+cycle、仓位/价格/费率快照 | 双腿账本+周期决定+Inbox+Outbox 提交 | 按原快照重跑；冲突复核 | 独立合约 lab |
| 充值→账本 | chain+事件唯一位置、canonical证据 | 唯一充值与账本同事务 | 重组进入授权调整 | exchange 内存状态模型；账本接线是目标 |
| 提现→签名/链 | withdrawalId、意图摘要、审批、Epoch、哈希历史 | 意图已持久化才允许外部调用；最终收据后销账 | UNKNOWN 留预占；查询原意图 | 内存状态/PAPER 只验证隔离实验；生产是目标 |
| Outbox/CDC→分析 | eventId、aggregateId、序号、schemaVersion、commit时间 | 下游按业务键幂等落地并达到水位 | 重放/补算保留版本 | 应用 Outbox 已有；CDC/流批平台是目标 |

生产事件信封建议包含 `eventId, eventType, schemaVersion, aggregateId, aggregateVersion, businessKey, occurredAt, committedAt, correlationId, causationId, payloadHash`。金融金额用十进制字符串或明确 scale 的整数，禁止 JSON 浮点隐式计算；敏感身份材料不进通用事件总线。该建议不是宣称当前全部事件已含这些字段。

## 6. 失败矩阵：不能靠重试掩盖的分叉

| 失败点 | 用户可见语义 | 必须保存 | 恢复动作 | 禁止动作 |
|---|---|---|---|---|
| HTTP 在提交前断开 | 未知，按原订单号查询 | 请求指纹/业务号 | 查询，允许同键幂等重放 | 自动换订单号 |
| HTTP 在提交后响应丢失 | 仍可能已受理/成交 | 数据库订单与决定 | 返回原事实 | 宣称失败后重复下单 |
| 风险/行情源陈旧 | 暂停新增风险 | 拒绝原因与规则版本 | 恢复数据并重新发起新决定 | 用旧价格默默继续 |
| 成交事务最后写失败 | 本事务未形成成交 | 可追踪错误 | 整体回滚，同键重试 | 留下订单但丢冻结 |
| Kafka 不可用 | 成交可已确定，交割待处理 | Outbox+在途 | 恢复发布与消费，观测积压 | 释放已成交资金 |
| 消费提交后 offset 未确认 | 可能重复通知 | Inbox+业务唯一键 | 重复无第二资金效果 | 根据重复消息重复付款 |
| Worker 丢租约后复活 | 旧 Worker 不得继续提交 | 单调 Epoch | 数据事务提交前围栏校验 | 仅靠进程内主节点标志 |
| 交割第二资产写失败 | 两种资产均未提交 | 原交割计划 | 整体回滚后重试 | 只补另一边余额 |
| 充值已入账后重组 | 调整/调查中 | 原入账与链证据 | 冻结必要范围，授权新分录 | 删除充值和历史账本 |
| 提现签名/广播超时 | UNKNOWN / 处理中 | 原意图、预占、任务与哈希 | 查签名任务及链状态 | 直接解冻或第二次支付 |
| 资金费任务重放 | 同周期结果不变 | 周期快照与业务决定 | 原快照幂等完成 | 按当前仓位重新扣费 |
| 财务对账不平 | 差异冻结待复核 | 截止水位与差异证据 | 定位来源，获批补偿 | 静默改余额让报表相等 |
| 数据任务重复/迟到 | 报表标记暂缺或订正 | 原事件与处理版本 | 去重、补算、版本化订正 | 删除迟到事件后宣称完整 |
| 灾备恢复 | 写入与签名受控恢复 | 备份点、未决意图、链状态 | 先重验再逐步开放 | 从数据库旧快照重发提现 |

## 7. 代码和测试证据索引

路径以仓库根目录为基准。下表对应源码与测试实际存在；列出的测试方法用于说明断言覆盖，不把“存在”写成“本轮已执行通过”。PostgreSQL/Kafka 集成测试依赖隔离数据库或 Docker，环境缺失时可能跳过，必须看实际报告。

| 能力 | 源码 / 迁移 | 对应测试与关键断言 |
|---|---|---|
| 用户/KYC/盘前决定 | `src/main/java/dev/fincore/application/TradingLifecycleService.java`；`src/main/resources/db/migration/V6__trading_lifecycle.sql` | `src/test/java/dev/fincore/TradingLifecycleIntegrationTest.java`：`verifiedUsersPassRiskAccountMarketAndMatchingChain`、`rejectedDecisionIsAuditableAndCannotBeChangedOnReplay`、`staleMarketQuoteFailsClosed` |
| 有界准入 | `src/main/java/dev/fincore/application/TradingOrderCoordinator.java`；`src/main/java/dev/fincore/infrastructure/concurrent/StripedTaskExecutor.java` | `src/test/java/dev/fincore/infrastructure/concurrent/StripedTaskExecutorTest.java`；HTTP 有界负载见 `SpotDeliveryKafkaIntegrationTest` |
| 持久化撮合 | `src/main/java/dev/fincore/application/MatchingService.java`；`src/main/java/dev/fincore/infrastructure/persistence/mapper/MatchingMapper.java`；`src/main/resources/db/migration/V3__matching_engine.sql` | `src/test/java/dev/fincore/MatchingIntegrationTest.java`：价格/时间优先、Maker 价格、同键冲突、并发重放、拥有者撤单 |
| 可用/预占/在途 | `src/main/java/dev/fincore/application/SpotFundsService.java`；`src/main/java/dev/fincore/infrastructure/persistence/mapper/SpotFundsMapper.java`；`src/main/resources/db/migration/V8__spot_funds_delivery.sql` | `src/test/java/dev/fincore/SpotFundsIntegrationTest.java`：`partialFillPriceImprovementAndCancellationPreservePending`、`concurrentSymbolsShareOneBudget`、`reconciliationFreezesDifferenceAndHistoryIsImmutable` |
| 现货双资产交割 | `src/main/java/dev/fincore/application/SpotDeliveryService.java`；`src/main/java/dev/fincore/domain/SpotDeliveryCommand.java` | 同上测试：最后写失败整体回滚、重复/乱序消息、旧 Worker 拒绝；`src/test/java/dev/fincore/application/SpotDeliveryServiceTest.java` |
| Outbox/Kafka/围栏 | `src/main/java/dev/fincore/messaging/OutboxPublisher.java`；`src/main/java/dev/fincore/messaging/SettlementListener.java`；`src/main/java/dev/fincore/application/ShardLeaseService.java` | `src/test/java/dev/fincore/SpotDeliveryKafkaIntegrationTest.java`：消费者暂停恢复、Broker 中断、全资产对账、隔离库备份恢复 |
| 通用单资产结算/冲正 | `src/main/java/dev/fincore/application/SettlementService.java`；`src/main/java/dev/fincore/application/CompensationService.java`；`src/main/java/dev/fincore/domain/BalancedJournal.java` | `src/test/java/dev/fincore/SettlementIntegrationTest.java`；`src/test/java/dev/fincore/SettlementCorrectnessPostgresTest.java` |
| 权威重算与派生修复 | `src/main/java/dev/fincore/application/AccountService.java`；`src/main/java/dev/fincore/application/ReconciliationService.java`；`src/main/java/dev/fincore/application/TradeReliabilityService.java`；`src/main/resources/db/migration/V4__trade_sync_reconciliation.sql` | `src/test/java/dev/fincore/TradeReliabilityIntegrationTest.java`：`outOfOrderDuplicateAndMissingEventRepairConverges`、`mismatchAndGhostTradeAreRebuiltOrQuarantined`、`repairRechecksSourceBeforeQuarantiningLateAuthoritativeTrade`；资金差异冻结见 `SpotFundsIntegrationTest` |
| 独立合约持久化实验 | `src/main/java/dev/fincore/application/DerivativesLabService.java`；`src/main/java/dev/fincore/infrastructure/persistence/mapper/DerivativesLabMapper.java`；`src/main/resources/db/migration/V7__derivatives_lab.sql` | `src/test/java/dev/fincore/DerivativesLabIntegrationTest.java`：跨交易对预算、资金费周期、平仓后快照、Outbox 失败回滚、并发只减仓、补保证金使强平快照失效、旧 Worker 与过期/未来标记价拒绝 |
| 行情/API/订单/FIX/监察/费率 | `src/main/java/dev/fincore/exchange/MarketDataReliability.java`、`TradingApiSecurity.java`、`OrderPolicyEngine.java`、`FixOmsReconciler.java`、`MarketSurveillanceEngine.java`、`FeeEngine.java` | `src/test/java/dev/fincore/exchange/ExchangeCoverageLabTest.java`：缺口恢复、来源异常、缓冲有界、IOC/FOK/Post-only、STP、UNKNOWN 回报收敛、签名重放、费率冲正 |
| 恢复/风险/充提领域模型 | `src/main/java/dev/fincore/exchange/MatchingRecoveryLog.java`、`DerivativeRiskEngine.java`、`DigitalAssetWorkflow.java` | 同上：`matchingSnapshotReplayIsDeterministicAndFenced`、`matchingReplayStopsAtSequenceGap`、`derivativeRiskSeparatesCrossAndIsolatedBuckets`、`derivativeFundingAndLiquidationWaterfallAreDeterministic`、`creditedDepositReorgRequiresAdjustmentInsteadOfDeletion`、`withdrawalReplacementChainKeepsOneBusinessIntent` |
| PAPER 离线链执行 | `experiments/chain-execution/src/main/java/dev/fincore/chain/ExecutionEngine.java`；`Models.java` | `experiments/chain-execution/src/test/java/dev/fincore/chain/ExecutionEngineTest.java`、`ExecutionFaultTest.java`、`JournalGuardTest.java`：合成资金占用、未知恢复、并发与账本保护 |
| 真实只读/无签名模拟 | `experiments/chain-execution/src/main/java/dev/fincore/chain/readonly/ReadOnlyRpc.java`、`SolanaReadiness.java`、`UnsignedTransactionGuard.java` | 同模块 `readonly/ReadOnlyRpcTest.java`、`SolanaReadinessTest.java`、`UnsignedTransactionGuardTest.java`：网络/方法白名单、字节合同、超时与负向模拟；不证明签名或广播能力 |

## 8. 下一步验收按闭环推进

完整交易所不能靠同时新增十四个空服务完成。每次接线以一个可审计闭环交付，并带正常、重复、并发、结果未知、依赖中断、接管、对账与恢复证据。

1. **身份与权限闭环：** 可信 KYC 回调、统一鉴权、产品授权、Key 撤销、防重放和操作审计接到实际受控入口。
2. **资金进出闭环：** 资金/交易账户与划转、测试网络充值扫描、确认/重组、隔离签名工作流、提现 UNKNOWN 恢复，最终形成原币托管对账；先完成测试网络和合成资产验收。
3. **现货经济闭环：** 费率版本、返佣、所有订单语义、私有回报与盘口序列接到现有持久化撮合；用部分成交/撤单/停机重放验证总额守恒。
4. **合约独立闭环：** 产品、仓位、保证金、撮合、资金费水位、强平真实执行回报、损失处置和到期结算逐步连接；不得直接把现货账户或模拟结算池当生产保证金池。
5. **数据与运营闭环：** CDC/流批口径、完整性水位、财务关账、案件/客服、上下市和配置审批连到真实事件，分析系统保持只读资金权威边界。
6. **恢复与治理闭环：** 隔离环境恢复全部依赖，证明旧 Worker 与旧签名任务不能产生第二次资金效果，核对恢复前后资产与负债，再讨论可测的 RTO/RPO 和容量目标。

相关既有手册：[现货资金闭环](spot-funds-closure.md)、[原用户到对账链路](full-trading-lifecycle.md)、[交易所能力实验](exchange-core-capability-lab.md)、[撮合实现](matching-engine.md)、[链上资产可靠性](blockchain-digital-asset-reliability.md)、[恢复容量证据](recovery-capacity-evidence.md)、[安全发布](safe-release.md)。
