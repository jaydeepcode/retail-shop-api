package com.mangle.retailshopapp.water.service;

import java.math.BigDecimal;
import java.util.ArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.mangle.retailshopapp.customer.repo.CustomerDetailsRepository;
import com.mangle.retailshopapp.customer.repo.CustomerTripLedgerRepository;
import com.mangle.retailshopapp.recharge.model.RcTxnPayment;
import com.mangle.retailshopapp.recharge.repo.RcTxnPaymentRepository;
import com.mangle.retailshopapp.sales.model.RcTxnHeader;
import com.mangle.retailshopapp.sales.service.RcTxnHeaderService;
import com.mangle.retailshopapp.user.service.StaffIdentityResolver;
import com.mangle.retailshopapp.water.model.CustomerPayment;
import com.mangle.retailshopapp.water.model.PaymentMethod;
import com.mangle.retailshopapp.water.repo.WaterPurchasePartyRepo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code persistPayment} writes the new {@code rc_txn_payment} shape, never the
 * legacy {@code CRDT} marker (next-session-s6.md step 2, design-domain.md R4).
 *
 * <p>⚠ Verified by making it fail: reverting {@code generateRechargeCashTransaction}
 * and {@code persistPayment} to the pre-S6 code — {@code amt_returned =
 * -amount} for UPI, a {@code CRDT} row written via {@code saveTransactionDetails} —
 * fails both assertions on {@code header.getAmtReturned()} and the
 * {@code never()} check below. That old encoding is exactly what V14's
 * {@code CHECK (amt_returned >= 0)} rejects on cutover day.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("Water's persistPayment writes rc_txn_payment directly, not the legacy CRDT marker")
class WaterTransactionServiceTest {

    @Mock
    private WaterPurchasePartyRepo waterPurchasePartyRepo;

    @Mock
    private RcTxnHeaderService txnHeaderService;

    @Mock
    private RcTxnPaymentRepository txnPaymentRepository;

    @Mock
    private CustomerTripLedgerRepository customerTripLedgerRepository;

    @Mock
    private CustomerDetailsRepository customerDetailsRepository;

    @Mock
    private FlowRateService flowRateService;

    @Mock
    private PumpAutoStopService pumpAutoStopService;

    @Mock
    private WaterLedgerPostings waterLedgerPostings;

    @Mock
    private StaffIdentityResolver staffIdentity;

    @InjectMocks
    private WaterTransactionService service;

    @BeforeEach
    void stubCollaborators() {
        when(customerTripLedgerRepository.findLatestTransactionsAfterZeroBalance(any()))
                .thenReturn(new ArrayList<>());
        when(customerTripLedgerRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(txnHeaderService.saveTransaction(any())).thenAnswer(inv -> {
            RcTxnHeader header = inv.getArgument(0);
            header.setTxnId(501);
            return header;
        });
    }

    @Test
    @DisplayName("UPI: amt_returned stays zero; the tender is a positive UPI line")
    void upiWritesAPositiveUpiTender() {
        CustomerPayment payment = new CustomerPayment();
        payment.setPaymentAmount(new BigDecimal("500.00"));
        payment.setPaymentMode(PaymentMethod.UPI);

        service.persistPayment(7, payment, "staff");

        ArgumentCaptor<RcTxnHeader> headerCaptor = ArgumentCaptor.forClass(RcTxnHeader.class);
        verify(txnHeaderService).saveTransaction(headerCaptor.capture());
        RcTxnHeader header = headerCaptor.getValue();
        assertEquals(BigDecimal.ZERO, header.getAmtReturned());
        assertEquals(BigDecimal.ZERO, header.getAmtTndred());

        ArgumentCaptor<RcTxnPayment> paymentCaptor = ArgumentCaptor.forClass(RcTxnPayment.class);
        verify(txnPaymentRepository).save(paymentCaptor.capture());
        RcTxnPayment tender = paymentCaptor.getValue();
        assertEquals("UPI", tender.getLineType());
        assertEquals(new BigDecimal("500.00"), tender.getAmount());
        assertEquals(501, tender.getId().getTxnId().intValue());

        // The legacy CRDT marker in rc_txn_details must never be written again.
        verify(txnHeaderService, never()).saveTransactionDetails(any());
    }

    @Test
    @DisplayName("CASH: amt_tndred carries the amount; the tender is a positive CASH line")
    void cashWritesAPositiveCashTender() {
        CustomerPayment payment = new CustomerPayment();
        payment.setPaymentAmount(new BigDecimal("300.00"));
        payment.setPaymentMode(PaymentMethod.CASH);

        service.persistPayment(7, payment, "staff");

        ArgumentCaptor<RcTxnHeader> headerCaptor = ArgumentCaptor.forClass(RcTxnHeader.class);
        verify(txnHeaderService).saveTransaction(headerCaptor.capture());
        RcTxnHeader header = headerCaptor.getValue();
        assertEquals(BigDecimal.ZERO, header.getAmtReturned());
        assertEquals(new BigDecimal("300.00"), header.getAmtTndred());

        ArgumentCaptor<RcTxnPayment> paymentCaptor = ArgumentCaptor.forClass(RcTxnPayment.class);
        verify(txnPaymentRepository).save(paymentCaptor.capture());
        assertEquals("CASH", paymentCaptor.getValue().getLineType());
    }
}
