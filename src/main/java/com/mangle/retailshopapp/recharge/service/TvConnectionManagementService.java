package com.mangle.retailshopapp.recharge.service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mangle.retailshopapp.apierror.TvConnectionNotFound;
import com.mangle.retailshopapp.apierror.UnknownOperatorException;
import com.mangle.retailshopapp.recharge.domain.ServiceType;
import com.mangle.retailshopapp.recharge.model.RcDishtvDtls;
import com.mangle.retailshopapp.recharge.model.RcOperator;
import com.mangle.retailshopapp.recharge.model.request.AddTvConnectionRequest;
import com.mangle.retailshopapp.recharge.model.request.EditTvConnectionRequest;
import com.mangle.retailshopapp.recharge.repo.RcDishtvDtlsRepository;

/**
 * Add, edit and retire a TV connection (next-session-tv-connections.md §2).
 *
 * <p>No ledger involvement anywhere in this (§20.7): {@code rc_dishtv_dtls} has
 * no amount or account columns, and nothing in the chart of accounts
 * references it. Pure reference-data management.
 *
 * <p>No customer-link editing anywhere (§20.2): {@code CUST_ID}, wherever V18
 * has set it, is never read or written here.
 */
@Service
public class TvConnectionManagementService {

    private final RcDishtvDtlsRepository connections;
    private final OperatorConfigService config;
    private final Clock clock;

    public TvConnectionManagementService(RcDishtvDtlsRepository connections,
                                         OperatorConfigService config, Clock clock) {
        this.connections = connections;
        this.config = config;
        this.clock = clock;
    }

    /**
     * Looks a connection up by its box number, for the controller's
     * duplicate-add check (§2 — same pattern as endpoint #5's duplicate-mobile
     * case, design-api.md:274).
     */
    @Transactional(readOnly = true)
    public Optional<RcDishtvDtls> find(String dishtvNo) {
        return connections.findById(dishtvNo);
    }

    /**
     * Adds a box. The caller (the controller) must have already checked
     * {@link #find} for a duplicate — {@code dishtvNo} is a client-supplied
     * PRIMARY KEY, and {@code JpaRepository.save} would silently UPDATE an
     * existing row with that id rather than inserting a second one.
     */
    @Transactional
    public RcDishtvDtls add(AddTvConnectionRequest request) {
        RcOperator operator = requireActiveTvOperator(request.operatorCode());

        RcDishtvDtls connection = new RcDishtvDtls();
        connection.setDishtvNo(request.dishtvNo().trim());
        connection.setDishtvTyp(operator.getOperatorCode());
        connection.setContactNum(blankToNull(request.contactNum()));
        connection.setName(blankToNull(request.name()));
        connection.setWhatsappNum(blankToNull(request.whatsappNum()));
        connection.setActive(true);
        return connections.save(connection);
    }

    /**
     * Edits {@code contactNum}/{@code name}/{@code whatsappNum} only.
     * {@code dishtvNo} and {@code operatorCode} are immutable once a
     * connection exists (§20.11) — this method has no way to touch either,
     * because {@link EditTvConnectionRequest} carries no field for them.
     */
    @Transactional
    public RcDishtvDtls edit(String dishtvNo, EditTvConnectionRequest request) {
        RcDishtvDtls connection = requireConnection(dishtvNo);
        connection.setContactNum(blankToNull(request.contactNum()));
        connection.setName(blankToNull(request.name()));
        connection.setWhatsappNum(blankToNull(request.whatsappNum()));
        return connection;
    }

    /**
     * Retires a connection. Idempotent on an already-retired one — a second
     * call returns the existing retired state rather than 409, the same
     * convention {@code RechargeFulfilmentService.markCompleted}/{@code
     * markFailed} use for a repeat call that finds the target state already
     * reached.
     */
    @Transactional
    public RcDishtvDtls retire(String dishtvNo, String reason) {
        RcDishtvDtls connection = requireConnection(dishtvNo);
        if (!connection.isActive()) {
            return connection;
        }
        connection.setActive(false);
        connection.setRetiredOn(LocalDate.now(clock));
        connection.setRetiredReason(blankToNull(reason));
        return connection;
    }

    private RcDishtvDtls requireConnection(String dishtvNo) {
        return connections.findById(dishtvNo)
                .orElseThrow(() -> new TvConnectionNotFound(dishtvNo));
    }

    /**
     * Must resolve to an ACTIVE TV operator (§2) — reuses the picker's own
     * rule ({@code OperatorConfigService.requireSelectable}) rather than a
     * separate check, so a retired or sentinel code is refused here exactly
     * as it would be at the counter.
     */
    private RcOperator requireActiveTvOperator(String operatorCode) {
        RcOperator operator = config.requireSelectable(operatorCode);
        if (operator.getRechargeKind() != ServiceType.TV) {
            throw new UnknownOperatorException(operatorCode);
        }
        return operator;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
