package dev.fincore.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fincore.infrastructure.persistence.mapper.CompensationMapper;
import dev.fincore.infrastructure.persistence.mapper.LedgerMapper;
import dev.fincore.infrastructure.persistence.mapper.OutboxMapper;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 反向补偿必须基于可用余额（扣除现货预占与在途）校验，并拒绝缺失原单与同账户透支。 */
class CompensationServiceTest {
    /** 收款方总余额充足但可用余额被现货预占耗尽时，必须标记 FAILED 而非写账本后失败回滚。 */
    @Test
    void reservedFundsOnPayeeMarkCompensationFailedInsteadOfThrowing() {
        CompensationMapper compensations = mock(CompensationMapper.class);
        LedgerMapper ledger = mock(LedgerMapper.class);
        OutboxMapper outbox = mock(OutboxMapper.class);
        UUID payer = UUID.randomUUID();
        UUID payee = UUID.randomUUID();
        UUID feeAccount = UUID.randomUUID();
        when(compensations.insert(any(), anyString(), anyString(), anyString())).thenReturn(1);
        when(compensations.lockOriginal("order-1")).thenReturn(new CompensationMapper.OriginalSettlementRow(
            "order-1", payer, payee, feeAccount, "USDT", new BigDecimal("100"), BigDecimal.ONE, "SUCCESS"));
        when(ledger.lockAccount(payer)).thenReturn(new LedgerMapper.LockedAccountRow(
            payer, "USDT", "USER", BigDecimal.ZERO, BigDecimal.ZERO));
        // 总余额 100 看似足够，但其中 80 已被现货订单预占，实际可用仅 20。
        when(ledger.lockAccount(payee)).thenReturn(new LedgerMapper.LockedAccountRow(
            payee, "USDT", "USER", new BigDecimal("100"), new BigDecimal("20")));
        when(ledger.lockAccount(feeAccount)).thenReturn(new LedgerMapper.LockedAccountRow(
            feeAccount, "USDT", "SYSTEM_FEE", new BigDecimal("5"), new BigDecimal("5")));

        CompensationService service = new CompensationService(compensations, ledger, outbox, new ObjectMapper());
        CompensationService.CompensationOutcome outcome = service.compensate("order-1", "spot hold test");

        assertEquals("FAILED", outcome.status());
        verify(compensations).markFailed(any());
        verify(ledger, never()).insertTransaction(any(), anyString(), anyString(), anyString());
        verify(ledger, never()).debit(any(), any());
    }

    /** 收款方与手续费账户相同时，必须按本金加手续费总额核验可用余额。 */
    @Test
    void samePayeeAndFeeAccountChecksCombinedDebitAmount() {
        CompensationMapper compensations = mock(CompensationMapper.class);
        LedgerMapper ledger = mock(LedgerMapper.class);
        OutboxMapper outbox = mock(OutboxMapper.class);
        UUID payer = UUID.randomUUID();
        UUID sharedAccount = UUID.randomUUID();
        when(compensations.insert(any(), anyString(), anyString(), anyString())).thenReturn(1);
        when(compensations.lockOriginal("order-2")).thenReturn(new CompensationMapper.OriginalSettlementRow(
            "order-2", payer, sharedAccount, sharedAccount, "USDT",
            new BigDecimal("8"), new BigDecimal("5"), "SUCCESS"));
        when(ledger.lockAccount(payer)).thenReturn(new LedgerMapper.LockedAccountRow(
            payer, "USDT", "USER", BigDecimal.ZERO, BigDecimal.ZERO));
        // 可用余额 10 单独满足 8 和 5，但不足以同时扣回 8 + 5 = 13。
        when(ledger.lockAccount(sharedAccount)).thenReturn(new LedgerMapper.LockedAccountRow(
            sharedAccount, "USDT", "USER", new BigDecimal("10"), new BigDecimal("10")));

        CompensationService service = new CompensationService(compensations, ledger, outbox, new ObjectMapper());
        CompensationService.CompensationOutcome outcome = service.compensate("order-2", "combined debit check");

        assertEquals("FAILED", outcome.status());
        verify(compensations).markFailed(any());
        verify(ledger, never()).insertTransaction(any(), anyString(), anyString(), anyString());
    }

    /** 原始结算单不存在时应抛出明确的业务参数异常而非空指针。 */
    @Test
    void missingOriginalSettlementThrowsIllegalArgumentException() {
        CompensationMapper compensations = mock(CompensationMapper.class);
        when(compensations.insert(any(), anyString(), anyString(), anyString())).thenReturn(1);
        when(compensations.lockOriginal("missing-order")).thenReturn(null);

        CompensationService service = new CompensationService(
            compensations, mock(LedgerMapper.class), mock(OutboxMapper.class), new ObjectMapper());

        assertThrows(IllegalArgumentException.class, () -> service.compensate("missing-order", "not found"));
    }
}
