package com.mangle.retailshopapp.reports;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.reports.model.response.DriftReportResponse;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse.FloatDrift;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse.MissingVoucher;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse.RechargeAmountDrift;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse.UnbalancedVoucher;
import com.mangle.retailshopapp.reports.model.response.DriftReportResponse.WaterBalanceDrift;
import com.mangle.retailshopapp.reports.repo.DriftRepository;
import com.mangle.retailshopapp.settings.SettingService;

/**
 * Endpoint 17 — {@code GET /reports/drift}, the six checks of
 * design-ledger.md §6.4 in one response. Always 200: there is no input to get
 * wrong, only rows to report or not.
 */
@Service
public class DriftReportService {

    private final DriftRepository drift;
    private final SettingService settings;

    public DriftReportService(DriftRepository drift, SettingService settings) {
        this.drift = drift;
        this.settings = settings;
    }

    @Transactional(readOnly = true)
    public DriftReportResponse report() {
        var openingDate = settings.ledgerOpeningDate();

        List<UnbalancedVoucher> unbalanced = drift.unbalancedOrUnsealedVouchers().stream()
                .map(UnbalancedVoucher::from).toList();
        var ledgerNetBalance = drift.ledgerNetBalance().setScale(2);
        List<WaterBalanceDrift> water = drift.waterBalanceDrift().stream()
                .map(WaterBalanceDrift::from).toList();
        List<FloatDrift> floats = drift.floatDrift().stream().map(FloatDrift::from).toList();

        // Queries 4 and 5 (design-ledger.md §6.4) filter on TXN_DTTM >=
        // goLiveDate. With no D yet there is no go-live date to filter from,
        // so neither can be meaningfully run — empty rather than guessed.
        List<RechargeAmountDrift> recharge = openingDate
                .map(d -> drift.rechargeAmountDrift(d).stream().map(RechargeAmountDrift::from).toList())
                .orElse(List.of());
        List<MissingVoucher> missing = openingDate
                .map(d -> drift.missingVouchers(d).stream().map(MissingVoucher::from).toList())
                .orElse(List.of());

        return new DriftReportResponse(
                openingDate.orElse(null), unbalanced, ledgerNetBalance, water, recharge, missing, floats);
    }
}
