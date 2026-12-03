package com.mangle.retailshopapp.testsupport;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A real {@code rs_cust_dtls} row for tests that post an {@code AR_*}/
 * {@code ADV_*} leg — {@code REQUIRES_PARTY = TRUE} on those accounts and
 * {@code fk_line_party} both need a row for {@code PARTY_CUST_ID} to point at,
 * not a fixture-table customer.
 *
 * <p>Extracted because the same two lines were written out by hand in
 * {@code TicketLedgerPostingsTest}, {@code TicketBookingServiceTest} (twice)
 * and {@code WaterLedgerPostingsTest} before this existed.
 */
public final class CustomerFixtures {

    private CustomerFixtures() {
    }

    /** The common case, where which customer it is doesn't matter to the test. */
    public static Integer aCustomer(JdbcTemplate jdbc) {
        return aCustomer(jdbc, "Ramesh", "Pawar", "9960448201");
    }

    public static Integer aCustomer(JdbcTemplate jdbc, String firstName, String lastName,
            String contactNum) {
        jdbc.update("INSERT INTO rs_cust_dtls (FIRST_NAME, LAST_NAME, CONTACT_NUM) "
                + "VALUES (?, ?, ?)", firstName, lastName, contactNum);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Integer.class);
    }
}
