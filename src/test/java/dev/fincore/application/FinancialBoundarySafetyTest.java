package dev.fincore.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.domain.SettlementCommand;
import dev.fincore.infrastructure.persistence.mapper.AccountMapper;
import dev.fincore.infrastructure.persistence.mapper.FeeAggregationMapper;
import dev.fincore.infrastructure.persistence.mapper.LedgerMapper;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import dev.fincore.infrastructure.persistence.mapper.SettlementMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.EmptyResultDataAccessException;

/** 账户查询、结算加锁与手续费归集必须安全处理缺失记录并校验全部资金写入行数。 */
class FinancialBoundarySafetyTest {
    /** 查询不存在的账户应返回 404 语义异常，而不是空指针 500。 */
    @Test
    void accountLookupRejectsMissingAccountWithNotFoundException() {
        AccountMapper mapper = mock(AccountMapper.class);
        UUID missing = UUID.randomUUID();
        AccountService service = new AccountService(mapper);

        assertThrows(EmptyResultDataAccessException.class, () -> service.get(missing));
        assertThrows(EmptyResultDataAccessException.class, () -> service.ledgerSummary(missing));
    }

    /** 结算命令引用不存在账户时应抛出明确参数错误而非空指针。 */
    @Test
    void settlementRejectsMissingAccountWithIllegalArgumentException() {
        SettlementMapper settlements = mock(SettlementMapper.class);
        LedgerMapper ledger = mock(LedgerMapper.class);
        UUID payer = UUID.randomUUID();
        UUID payee = UUID.randomUUID();
        UUID fee = UUID.randomUUID();
        when(settlements.insertInbox(anyString(), anyString())).thenReturn(1);
        when(settlements.insertOrder(any())).thenReturn(1);
        when(settlements.transition(anyString(), anyString(), anyString(), any())).thenReturn(1);
        when(ledger.lockAccount(any())).thenReturn(null);

        SettlementService service = new SettlementService(settlements, ledger, mock(OutboxMapper.class),
            new ObjectMapper(), new SimpleMeterRegistry(), mock(ShardLeaseService.class));
        SettlementCommand command = new SettlementCommand("msg-missing", "order-missing",
            payer, payee, fee, "USDT", BigDecimal.TEN, BigDecimal.ONE);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.settle(command));
        assertEquals(true, error.getMessage().contains("account not found"));
    }

    /** 财资账户缺失或入账影响行数非 1 时，手续费归集必须显式失败回滚。 */
    @Test
    void feeAggregationRejectsMissingTreasuryAndFailedCredit() {
        FeeAggregationMapper feeMapper = mock(FeeAggregationMapper.class);
        LedgerMapper ledger = mock(LedgerMapper.class);
        UUID treasury = UUID.randomUUID();
        UUID shard = UUID.randomUUID();
        when(feeMapper.insertAggregation(anyString(), anyString(), any())).thenReturn(1);

        FeeAggregationService service = new FeeAggregationService(feeMapper, ledger);
        assertThrows(IllegalArgumentException.class, () -> service.aggregate("agg-missing", "USDT", treasury));

        when(ledger.findAccount(treasury)).thenReturn(new LedgerMapper.LockedAccountRow(
            treasury, "USDT", "SYSTEM_FEE_TREASURY", BigDecimal.ZERO, BigDecimal.ZERO));
        when(ledger.findFeeShardIds("USDT")).thenReturn(List.of(new LedgerMapper.AccountIdRow(shard)));
        when(ledger.lockAccount(treasury)).thenReturn(new LedgerMapper.LockedAccountRow(
            treasury, "USDT", "SYSTEM_FEE_TREASURY", BigDecimal.ZERO, BigDecimal.ZERO));
        when(ledger.lockAccount(shard)).thenReturn(new LedgerMapper.LockedAccountRow(
            shard, "USDT", "SYSTEM_FEE_SHARD", BigDecimal.TEN, BigDecimal.TEN));
        when(ledger.debitExact(shard, BigDecimal.TEN, BigDecimal.TEN)).thenReturn(1);
        when(ledger.credit(treasury, BigDecimal.TEN)).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.aggregate("agg-credit-fail", "USDT", treasury));
        verify(feeMapper, org.mockito.Mockito.never()).markSuccess(anyString(), any());
    }
}
