package com.mangle.retailshopapp.user.service;

import java.security.Principal;

import org.springframework.stereotype.Component;

import com.mangle.retailshopapp.user.model.User;
import com.mangle.retailshopapp.user.repo.UserRepository;

/**
 * The staff member's {@code rc_user.id}, from a username or an authenticated
 * {@link Principal} — never from a request body. §3.5's whole authorisation
 * model rests on this being the authenticated identity: "the control is the
 * record — {@code extendedBy}, {@code extendedAt}, {@code note} taken from
 * {@code Principal}." A client-supplied staff id would make the record
 * worthless.
 *
 * <p>Null-tolerant, in both directions: a {@code null} principal/username
 * resolves to {@code null}, and one that doesn't resolve to a real account
 * (auto-stop's {@code "AUTO_STOP"}, for one) also resolves to {@code null}
 * rather than throwing. {@code CRE_BY} is genuinely nullable for this reason —
 * every backfilled historical row has none, and a machine-triggered posting
 * has no staff member to name.
 *
 * <p>Extracted because this exact lookup — {@code findByUsername}, then
 * {@code null} or {@code getId()} — was written out by hand in five places
 * ({@code VoucherController}, {@code AccountsController},
 * {@code RechargeController}, {@code TicketController}, and
 * {@code WaterTransactionService}) before this component existed. One place
 * to get it right.
 */
@Component
public class StaffIdentityResolver {

    private final UserRepository users;

    public StaffIdentityResolver(UserRepository users) {
        this.users = users;
    }

    public Integer resolve(Principal principal) {
        return principal == null ? null : resolve(principal.getName());
    }

    public Integer resolve(String username) {
        if (username == null) {
            return null;
        }
        // findByUsername returns the entity or null rather than an Optional,
        // which is the existing repository's signature and not this
        // component's to change.
        User user = users.findByUsername(username);
        return user == null ? null : user.getId();
    }
}
