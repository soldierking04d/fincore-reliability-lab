package dev.fincore.infrastructure.persistence.mapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 有界模拟交易所持久化接口；所有写入都位于持有会话锁的事务中。
 * PostgreSQL 内的账本、成交、回执和 Inbox 历史只追加，不允许覆盖或删除。
 *
 * @author FinCore Reliability Lab
 * @since 1.5.0
 */
public interface ExchangeSandboxMapper {
    /**
     * 新会话创建以数据库事务锁串行，存量会话重放不消耗容量。
     *
     * @return 数据库事务锁成功占位值
     */
    @Select("SELECT 1 FROM pg_advisory_xact_lock(731090105)")
    int lockCreation();

    /**
     * 保留历史且总量有界，不以定时删除金融事实回收容量。
     *
     * @return 已持久化会话数量
     */
    @Select("SELECT count(*) FROM lab_exchange_session")
    int sessionCount();

    /**
     * 访问账户、订单、回执或修改金融状态前，先锁定会话聚合。
     *
     * @param id 会话聚合编号
     * @return 已锁定会话快照；不存在时返回 null
     */
    @Select("SELECT * FROM lab_exchange_session WHERE session_id=#{id} FOR UPDATE")
    SessionRow lockSession(UUID id);

    /**
     * 并发创建由数据库主键裁决，不依靠 JVM 内的 Map。
     *
     * @param id 会话聚合编号
     * @param hash 会话能力密钥的哈希
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("INSERT INTO lab_exchange_session(session_id,token_hash) VALUES(#{id},#{hash}) ON CONFLICT DO NOTHING")
    int insertSession(@Param("id") UUID id, @Param("hash") String hash);

    /**
     * 持久化聚合版本与有界生命周期标记。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Update("""
        UPDATE lab_exchange_session SET state=#{state},delivery_paused=#{deliveryPaused},frozen=#{frozen},
          lose_response_armed=#{loseResponseArmed},reference_price=#{referencePrice},reference_at=#{referenceAt},
          mark_price=#{markPrice},revision=#{revision},sequence=#{sequence},updated_at=clock_timestamp()
        WHERE session_id=#{sessionId}
        """)
    int updateSession(SessionRow row);

    /**
     * 统一使用数据库当前时间，覆盖等待聚合锁期间经过的时间。
     *
     * @return 数据库当前 UTC 时间
     */
    @Select("SELECT clock_timestamp()")
    Instant now();

    /**
     * 保存点名称为内部常量，不拼接调用者提供的 SQL。
     */
    @Update("SAVEPOINT exchange_sandbox_command")
    void savepoint();

    /**
     * 可预期的业务拒绝不能残留部分金融变更。
     */
    @Update("ROLLBACK TO SAVEPOINT exchange_sandbox_command")
    void rollbackCommand();

    /**
     * 确认命令结果类型后释放保存点。
     */
    @Update("RELEASE SAVEPOINT exchange_sandbox_command")
    void releaseCommand();

    /**
     * 持有聚合锁后，始终按确定性的 UUID 顺序锁定账户。
     *
     * @param id 会话聚合编号
     * @return 该会话按 UUID 排序并锁定的账户
     */
    @Select("SELECT * FROM lab_exchange_account WHERE session_id=#{id} ORDER BY account_id FOR NO KEY UPDATE")
    List<AccountRow> accounts(UUID id);

    /**
     * 只有期初夹具可以创建非零期初余额；用户资金始终从零开始。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_account(account_id,session_id,actor,asset,opening_balance,balance,reserved,pending,position_margin)
        VALUES(#{accountId},#{sessionId},#{actor},#{asset},#{openingBalance},#{balance},#{reserved},#{pending},#{positionMargin})
        """)
    int insertAccount(AccountRow row);

    /**
     * 余额更新不能覆盖期初事实或账户归属。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Update("""
        UPDATE lab_exchange_account SET balance=#{balance},reserved=#{reserved},pending=#{pending},position_margin=#{positionMargin}
        WHERE session_id=#{sessionId} AND account_id=#{accountId}
        """)
    int updateAccount(AccountRow row);

    /**
     * 价格与时间优先选择基于有界订单簿及其持久化序号。
     *
     * @param id 会话聚合编号
     * @return 按持久化序号排序的订单
     */
    @Select("SELECT * FROM lab_exchange_order WHERE session_id=#{id} ORDER BY sequence")
    List<OrderRow> orders(UUID id);

    /**
     * 会话锁使订单创建与重复检查在同一聚合内串行执行。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_order(order_id,session_id,command_id,actor,market,side,price,quantity,filled,remaining,
          reserved,reserve_per_unit,reduce_only,status,sequence)
        VALUES(#{orderId},#{sessionId},#{commandId},#{actor},#{market},#{side},#{price},#{quantity},#{filled},#{remaining},
          #{reserved},#{reservePerUnit},#{reduceOnly},#{status},#{sequence})
        """)
    int insertOrder(OrderRow row);

    /**
     * 只允许变更成交数量、剩余预占和订单状态。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Update("""
        UPDATE lab_exchange_order SET filled=#{filled},remaining=#{remaining},reserved=#{reserved},status=#{status}
        WHERE session_id=#{sessionId} AND order_id=#{orderId}
        """)
    int updateOrder(OrderRow row);

    /**
     * 不可变成交事实把买卖双方订单关联到金融交割事实。
     *
     * @param id 会话聚合编号
     * @return 按持久化序号排序的成交事实
     */
    @Select("SELECT * FROM lab_exchange_trade WHERE session_id=#{id} ORDER BY sequence")
    List<TradeRow> trades(UUID id);

    /**
     * 成交事实不提供更新或删除接口。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_trade(trade_id,session_id,market,buy_order_id,sell_order_id,price,quantity,notional,sequence,delivery_id)
        VALUES(#{tradeId},#{sessionId},#{market},#{buyOrderId},#{sellOrderId},#{price},#{quantity},#{notional},#{sequence},#{deliveryId})
        """)
    int insertTrade(TradeRow row);

    /**
     * 持久化交割事实在 Worker 暂停或回执未知时仍会保留。
     *
     * @param id 会话聚合编号
     * @return 按创建时间排序的交割事实
     */
    @Select("SELECT * FROM lab_exchange_delivery WHERE session_id=#{id} ORDER BY created_at,delivery_id")
    List<DeliveryRow> deliveries(UUID id);

    /**
     * 在同一事务写入 Outbox 命令前，先持久化权威金额。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_delivery(delivery_id,session_id,kind,debit_actor,credit_actor,amount,quantity,price,
          buy_budget,sell_budget,reduce_only,status,attempts,duplicate_count,created_at,settled_at)
        VALUES(#{deliveryId},#{sessionId},#{kind},#{debitActor},#{creditActor},#{amount},#{quantity},#{price},
          #{buyBudget},#{sellBudget},#{reduceOnly},#{status},#{attempts},#{duplicateCount},#{createdAt},#{settledAt})
        """)
    int insertDelivery(DeliveryRow row);

    /**
     * 数据库触发器保护不可变事实和已交割终态。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Update("""
        UPDATE lab_exchange_delivery SET status=#{status},attempts=#{attempts},duplicate_count=#{duplicateCount},settled_at=#{settledAt}
        WHERE session_id=#{sessionId} AND delivery_id=#{deliveryId}
        """)
    int updateDelivery(DeliveryRow row);

    /**
     * 在隔离的线性合约模型中，双方净合约数量大小相等、方向相反。
     *
     * @param id 会话聚合编号
     * @return 该会话双方已交割的净仓位
     */
    @Select("SELECT * FROM lab_exchange_position WHERE session_id=#{id} ORDER BY actor")
    List<PositionRow> positions(UUID id);

    /**
     * 初始化空仓位，不伪造成交。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_position(session_id,actor,quantity,entry_price,margin,realized_pnl)
        VALUES(#{sessionId},#{actor},#{quantity},#{entryPrice},#{margin},#{realizedPnl})
        """)
    int insertPosition(PositionRow row);

    /**
     * 仓位、钱包与资金分桶必须在同一个 Worker 事务内写入。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Update("""
        UPDATE lab_exchange_position SET quantity=#{quantity},entry_price=#{entryPrice},margin=#{margin},realized_pnl=#{realizedPnl}
        WHERE session_id=#{sessionId} AND actor=#{actor}
        """)
    int updatePosition(PositionRow row);

    /**
     * 无论批准还是拒绝，都保留完整规范化请求与决定。
     *
     * @param id 会话聚合编号
     * @return 按创建时间排序的不可变命令回执
     */
    @Select("SELECT * FROM lab_exchange_command WHERE session_id=#{id} ORDER BY created_at,command_id")
    List<CommandRow> commands(UUID id);

    /**
     * 命令身份唯一约束是幂等的最终边界。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_command(session_id,command_id,type,request,status,reason)
        VALUES(#{sessionId},#{commandId},#{type},#{request},#{status},#{reason})
        """)
    int insertCommand(CommandRow row);

    /**
     * 按权威聚合序号查询审计证据。
     *
     * @param id 会话聚合编号
     * @return 按权威聚合序号排序的事件
     */
    @Select("SELECT * FROM lab_exchange_event WHERE session_id=#{id} ORDER BY sequence")
    List<EventRow> events(UUID id);

    /**
     * 追加事件；事件文本绝不包含会话能力密钥。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_event(event_id,session_id,sequence,type,detail)
        VALUES(#{eventId},#{sessionId},#{sequence},#{type},#{detail})
        """)
    int insertEvent(EventRow row);

    /**
     * 读取不可变账户变动，独立重算余额。
     *
     * @param id 会话聚合编号
     * @return 按创建时间排序的不可变账户变动
     */
    @Select("SELECT * FROM lab_exchange_ledger WHERE session_id=#{id} ORDER BY created_at,entry_id")
    List<LedgerRow> ledger(UUID id);

    /**
     * 每笔非零交割变动，在相同资产中都有等额反向分录。
     *
     * @param row 该会话内的完整持久化记录
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("""
        INSERT INTO lab_exchange_ledger(entry_id,session_id,delivery_id,account_id,actor,asset,delta,balance_after,reason)
        VALUES(#{entryId},#{sessionId},#{deliveryId},#{accountId},#{actor},#{asset},#{delta},#{balanceAfter},#{reason})
        """)
    int insertLedger(LedgerRow row);

    /**
     * 同一消息身份不能重新绑定到其他交割。
     *
     * @param id 会话聚合编号
     * @param message 稳定消息身份
     * @return 该消息关联的已处理交割身份；未处理时返回 null
     */
    @Select("SELECT delivery_id FROM lab_exchange_inbox WHERE session_id=#{id} AND message_id=#{message}")
    InboxRow inbox(@Param("id") UUID id, @Param("message") String message);

    /**
     * HELD 交割明确不写入 Inbox 成功记录。
     *
     * @param id 会话聚合编号
     * @param message 稳定消息身份
     * @param delivery 权威交割事实编号
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("INSERT INTO lab_exchange_inbox(session_id,message_id,delivery_id) VALUES(#{id},#{message},#{delivery})")
    int insertInbox(@Param("id") UUID id, @Param("message") String message, @Param("delivery") UUID delivery);

    /**
     * 一次性回执丢失是持久化、只追加的故障回执，不是账本状态。
     *
     * @param id 会话聚合编号
     * @param command 唯一命令身份编号
     * @return 该命令已经记录的回执丢失次数
     */
    @Select("SELECT count(*) FROM lab_exchange_response_loss WHERE session_id=#{id} AND command_id=#{command}")
    int responseLost(@Param("id") UUID id, @Param("command") UUID command);

    /**
     * 同一命令重放必须获得正常结果，不能再次丢失回执。
     *
     * @param id 会话聚合编号
     * @param command 唯一命令身份编号
     * @return 受影响行数；1 表示唯一目标写入成功，0 表示冲突或目标不存在
     */
    @Insert("INSERT INTO lab_exchange_response_loss(session_id,command_id) VALUES(#{id},#{command})")
    int insertResponseLoss(@Param("id") UUID id, @Param("command") UUID command);

    /** 公开快照绝不返回会话能力密钥的哈希。 */
    record SessionRow(UUID sessionId, String tokenHash, String state, boolean deliveryPaused, boolean frozen,
                      boolean loseResponseArmed, BigDecimal referencePrice, Instant referenceAt, BigDecimal markPrice,
                      long revision, long sequence, Instant createdAt, Instant updatedAt, Instant expiresAt) { }
    /** 数据库覆盖约束防止可用资金变为负数。 */
    record AccountRow(UUID accountId, UUID sessionId, String actor, String asset, BigDecimal openingBalance,
                      BigDecimal balance, BigDecimal reserved, BigDecimal pending, BigDecimal positionMargin) { }
    /** 持久化价格与时间优先订单，并保留未成交部分的资金预占。 */
    record OrderRow(UUID orderId, UUID sessionId, UUID commandId, String actor, String market, String side,
                    BigDecimal price, BigDecimal quantity, BigDecimal filled, BigDecimal remaining, BigDecimal reserved,
                    BigDecimal reservePerUnit, boolean reduceOnly, String status, long sequence) { }
    /** 不可变的实际撮合成交。 */
    record TradeRow(UUID tradeId, UUID sessionId, String market, UUID buyOrderId, UUID sellOrderId,
                    BigDecimal price, BigDecimal quantity, BigDecimal notional, long sequence, UUID deliveryId) { }
    /** 成交中 debitActor/creditActor 表示买方/卖方，现金转账中表示付款方/收款方。 */
    record DeliveryRow(UUID deliveryId, UUID sessionId, String kind, String debitActor, String creditActor,
                       BigDecimal amount, BigDecimal quantity, BigDecimal price, BigDecimal buyBudget, BigDecimal sellBudget,
                       boolean reduceOnly, String status, int attempts, int duplicateCount, Instant createdAt, Instant settledAt) { }
    /** 每个参与方仅持有一个线性逐仓净仓位。 */
    record PositionRow(UUID sessionId, String actor, BigDecimal quantity, BigDecimal entryPrice,
                       BigDecimal margin, BigDecimal realizedPnl) { }
    /** 后续资金或行情变化不能改写原先被拒绝的业务命令。 */
    record CommandRow(UUID sessionId, UUID commandId, String type, String request, String status,
                      String reason, Instant createdAt) { }
    /** 按时间顺序保留的操作审计。 */
    record EventRow(UUID eventId, UUID sessionId, long sequence, String type, String detail, Instant createdAt) { }
    /** 期初审计分录的变动额为零；有限初始夹具金额单独保留在 openingBalance。 */
    record LedgerRow(UUID entryId, UUID sessionId, UUID deliveryId, UUID accountId, String actor, String asset,
                     BigDecimal delta, BigDecimal balanceAfter, String reason, Instant createdAt) { }
    /** 显式 UUID 包装与仓库既有的 MyBatis 映射约定一致。 */
    record InboxRow(UUID deliveryId) { }
}
