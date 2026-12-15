package com.mangle.retailshopapp.recharge.service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import com.mangle.retailshopapp.recharge.domain.RechargeStatus;
import com.mangle.retailshopapp.recharge.domain.ServiceType;
import com.mangle.retailshopapp.recharge.model.RcOperator;
import com.mangle.retailshopapp.recharge.model.RcRecharge;
import com.mangle.retailshopapp.recharge.model.RefRechargeRoute;
import com.mangle.retailshopapp.recharge.repo.RcOperatorRepository;
import com.mangle.retailshopapp.recharge.repo.RefRechargeRouteRepository;
import com.mangle.retailshopapp.user.model.User;
import com.mangle.retailshopapp.user.repo.UserRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code toHistoryPage} — the staff name history was missing
 * (history.component.ts's "Two things missing here" note). The rest of the
 * mapper is already covered end to end through {@code RechargeHistoryServiceTest};
 * this is a plain unit test because the staff-name batching is the only new
 * logic, and none of it needs a database.
 */
@DisplayName("RechargeResponseMapper#toHistoryPage")
class RechargeResponseMapperTest {

    private final RcOperatorRepository operators = mock(RcOperatorRepository.class);
    private final RefRechargeRouteRepository routes = mock(RefRechargeRouteRepository.class);
    private final UserRepository users = mock(UserRepository.class);

    private final RechargeResponseMapper mapper = new RechargeResponseMapper(
            operators, routes, mock(OperatorConfigService.class), mock(FinancialYears.class),
            mock(com.mangle.retailshopapp.customer.repo.CustomerDetailsRepository.class),
            mock(CreditLedgerService.class), users);

    @Test
    @DisplayName("resolves CRE_BY to a username, batched for the whole page")
    void resolvesStaffName() {
        RcRecharge takenByStaff = recharge(1, 7);
        RcRecharge takenByAnotherStaff = recharge(2, 9);

        when(operators.findAll()).thenReturn(List.of());
        when(routes.findAll()).thenReturn(List.of());

        User seven = new User();
        seven.setId(7);
        seven.setUsername("counterstaff");
        User nine = new User();
        nine.setId(9);
        nine.setUsername("rpawar");
        when(users.findAllById(anyIterable())).thenReturn(List.of(seven, nine));

        var page = mapper.toHistoryPage(
                new PageImpl<>(List.of(takenByStaff, takenByAnotherStaff), PageRequest.of(0, 20), 2));

        assertEquals("counterstaff", page.getContent().get(0).staffName());
        assertEquals("rpawar", page.getContent().get(1).staffName());
    }

    @Test
    @DisplayName("a backfilled row with no CRE_BY gets no staff name, and no lookup for it")
    void noCreatorMeansNoName() {
        RcRecharge backfilled = recharge(3, null);

        when(operators.findAll()).thenReturn(List.of());
        when(routes.findAll()).thenReturn(List.of());
        when(users.findAllById(anyIterable())).thenReturn(List.of());

        var page = mapper.toHistoryPage(
                new PageImpl<>(List.of(backfilled), PageRequest.of(0, 20), 1));

        assertNull(page.getContent().get(0).staffName());
        verify(users).findAllById(List.of());
    }

    private static RcRecharge recharge(int id, Integer creBy) {
        RcRecharge r = new RcRecharge();
        r.setRechargeId(id);
        r.setRechargeKind(ServiceType.MOBILE);
        r.setTargetNumber("9876543210");
        r.setOperatorCode("RJIO");
        r.setRouteCode("A1TOPUP");
        r.setAmount(new BigDecimal("199.00"));
        r.setSurcharge(BigDecimal.ZERO.setScale(2));
        r.setStatusCode(RechargeStatus.COMPLETED);
        r.setRechargeDttm(LocalDateTime.now());
        r.setCreBy(creBy);
        return r;
    }
}
