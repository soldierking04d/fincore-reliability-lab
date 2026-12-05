---
name: wallet-and-custody-integration
description: 设计、对接或排障交易系统与钱包/托管服务（冷热钱包、MPC/HSM、链上节点）的异步通讯、充币扫块与 Reorg 回滚、提币先冻后提状态机、签名意图隔离、Gas 加速（RBF）与链上储备核对时使用；触发词包括钱包通讯、提币、充币、私钥隔离、MPC、HSM、Reorg、RBF、nonce 冲突。不适用于站内现货撮合与站内三桶记账（请转交 trading-execution-lifecycle / order-creation-and-idempotency）。
---

# 钱包与托管通讯、充提状态机与签名边界 Skill

> **铁律（Iron Law）**：业务层**永远零私钥接触**，只下发带唯一幂等键与风控签名的「签名意图（Signing Intent）」；提币必须**先冻后提、终态才解冻**；钱包 RPC 超时/503/回调丢失一律挂起为 `INTENT_UNKNOWN` 按原单查单，**严禁自动换单重发引发链上不可逆双花**。

## 1. 触发条件与边界分工

- **何时激活（Positive Triggers）**：
  - 业务系统对接自研钱包、冷热钱包体系、MPC/HSM 签名机或第三方托管 API；
  - 开发或治理充币扫块入账、确认数阈值管理与区块链重组（Reorg）防御；
  - 设计提币冻结、风控审批、广播追踪、Gas 加速（RBF）、失败解冻与冷热归集流程；
  - 处理提币卡单、nonce 冲突、合约精度换算或链上资产与内部总负债核对。
- **何时不激活（Negative Triggers → 转交路由）**：
  - 纯站内下单预占与撮合交割 → 转交 `order-creation-and-idempotency` / `trading-execution-lifecycle`；
  - 站内复式账本与内部对账冲正 → 转交 `reconciliation-and-fund-safety`；
  - 通用限流/配置推送发布 → 转交 `config-distribution-and-rollout`。

## 2. 强制红线与不变量

1. **业务层与私钥物理隔离**：交易/业务服务严禁持有、读取或日志打印私钥/助记词；任何出金必须经独立 `SigningIntentGuard` 校验后由隔离签名域执行。
2. **先冻后提，未达链上终态不解冻**：未在内部账本原子冻结资金（`available → frozen/pending_out`）前禁止下发意图；未取得链上确认成功或权威确认未广播/作废前，严禁提前解冻退钱。
3. **未知态挂起查单，绝不重发新交易**：链上交易不可撤回，任何 RPC 超时或回调丢失必须按原 `withdrawalId / intentId` 轮询钱包与链上状态收敛。
4. **严格区分已广播与已确认**：`BROADCASTED` 只代表进入内存池，必须满足目标链安全确认数（Confirmations）后才推进内部 `CONFIRMED` 终态。
5. **双向验签与回调仅作触发器**：钱包异步回调必须校验 mTLS/HMAC 签名、防重放时间戳与 `(txHash, logIndex/vout)` 唯一约束，且关键终态反查权威查询接口核实。

## 3. 标准化执行协议（Executable SOP）

### Phase 1：充币入账与 Reorg 回滚防御
1. 扫块服务以 `(chain, txHash, logIndex/vout)` 建数据库唯一索引，杜绝重复扫块双入账；
2. 校验合约白名单、交易回执 `status == 1` 与链上 `decimals` 整数最小单位换算（零浮点）；
3. 未达安全确认数前仅展示 `PENDING` 不可交易提现；监测到区块哈希分叉（Reorg）时，未入账记录回退，已入账异常立刻触发高优告警并冻结关联提现出口待人工复核。

### Phase 2：提币单向状态机与签名意图守卫
严格执行不可跳步单向状态机：
`REQUESTED → RISK_APPROVED → FUNDS_FROZEN → INTENT_SENT → SIGNED_BROADCASTED → CONFIRMED`（仅经权威确认未广播或链上确定失败后才可转入 `FAILED_RELEASED`）。
- 下发前由独立 Guard 强制核验：目标地址格式与黑白名单、链/币种/Memo 匹配、单笔与日累计限额、风控审批凭证、幂等意图摘要一致。

### Phase 3：超时、卡单、RBF 加速与手续费核算
- **通讯超时**：状态落为 `INTENT_UNKNOWN`，由对账补偿任务凭原 `intentId` 反查钱包状态，严禁自动签发新 nonce；
- **Gas 加速（RBF）**：同 `nonce` 替换加速必须绑定同一笔提币主单号，维护 `oldTxHash → newTxHash` 映射，防止两笔哈希重复记账；
- **手续费精确拆分**：用户固定提币费与链上实际 Gas 消耗差额记入独立系统手续费/Gas 盈亏科目，保证复式账本 100% 平衡。

### Phase 4：冷热钱包水位巡检、储备核对与仓库验证
- 定时核对「链上冷热钱包总资产」与「内部用户总负债 + 平台自有资产」，差额越阈立即告警并熔断自动提现出口；
- 核验仓库签名意图与权限边界实验测试：
  ```bash
  node --test experiments/authority-boundaries/models.test.mjs
  node experiments/authority-boundaries/verify.mjs
  ```
  *(注：若在外部独立钱包仓库执行，同步运行对应钱包状态机、RBF 与 Reorg 回归测试命令，禁止跳过验证)*

## 4. 反合理化红旗表（Anti-Rationalization）

| 常见偷懒借口（Rationalization） | 现实打脸与强制拦截动作（Reality & Gate） |
| --- | --- |
| “调用钱包接口 5 秒超时了，Spring Retry 自动重试 3 次就行” | 拒绝。超时可能钱包已经签名广播，自动重试换新单号会直接把真金白银打出去两次；必须转 `INTENT_UNKNOWN` 只读查单。 |
| “提币卡在链上半天没打包，先把余额解冻让用户重新提一笔吧” | 拒绝。内存池里的旧交易随时可能被矿工打包，提前解冻会导致用户再提一笔形成双花资损；必须先 RBF 替换或确认作废。 |
| “链上已经有 txHash 了，可以直接给用户显示充币成功并允许交易” | 拒绝。0 确认或低确认交易可能遭遇 Reorg 回滚，引发双花套利；必须等满各链安全确认数。 |
| “回调接口在内网，不用验签，直接按回调体改状态” | 拒绝。内网仍存在重放、脏数据与伪造风险；必须验签 + 唯一索引去重 + 关键终态反查权威状态。 |

## 5. 标准输出与交接契约

- `VERDICT`: `PASS` | `BLOCK` | `NEEDS_HUMAN_DECISION`
- `CUSTODY_SAFETY_AUDIT`: 私钥隔离 / 先冻后提 / 未知态查单 / 确认数与 Reorg / RBF 关联映射 / 链上储备核对逐项状态
- **上下游交接**：
  - 上游需求与新公链/币种接入契约 ← `requirement-intake-and-contract`
  - 链上与内部账本差额定位冻结 → `reconciliation-and-fund-safety`
  - 限额/白名单/熔断开关灰度下发 → `config-distribution-and-rollout`

## 6. 仓库可执行门禁与实证锚点

- 签名意图与权限边界实验：`experiments/authority-boundaries/SigningIntentGuard.java`、`experiments/authority-boundaries/models.test.mjs`、`experiments/authority-boundaries/verify.mjs`
- 数字资产可靠性与交易所 16 域说明：`docs/blockchain-digital-asset-reliability.md`、`docs/exchange-full-lifecycle.md`
- 线上演示与托管边界声明：<https://124.223.164.254/#transaction-boundaries>

## 7. 实战经验扩展蓝图（一线架构 + 跨行业迁移 + Tech Lead 视角）

- **场景 A（交易所冷热钱包通讯与充提安全实战）**：主导/参与业务系统与钱包/托管服务解耦设计，落地“业务层零私钥 + Signing Intent 幂等协议 + 单向充提状态机 + Reorg 监测 + 同 nonce RBF 映射 + 链上与账本每日储备核对”，在链上拥堵、Gas 飙升与钱包节点抖动下保持零双花、零错账`[确认槽位：对接公链数量、托管/MPC 形态与日均充提规模]`。
- **场景 B（跨行业迁移——跨境支付 / 银行通道 / 三方清结算）**：钱包异步状态机与“银行/支付通道打款通讯”高度同构——同样是外部不可逆资金出口、超时未知态不能盲重发、需要独立通道对账与熔断限额；这套协议可直接平移到电商代付、金融出金与跨境清结算网关`[确认槽位：支付或外部资金通道对接经验]`。
- **场景 C（技术负责人 / Tech Lead 视角——出金风控与应急熔断机制）**：建立分级出金风控体系（小额自动放行 + 大额多级人工复核 + 异常波动一键熔断开关 + 冷热钱包水位预警），把高危资损出口控制在可审计、可观测、可随时止血的制度框架内`[确认槽位：参与或主导的风控应急演练经验]`。
