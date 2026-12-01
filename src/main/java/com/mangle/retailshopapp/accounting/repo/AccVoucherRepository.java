package com.mangle.retailshopapp.accounting.repo;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.mangle.retailshopapp.accounting.model.AccVoucher;

@Repository
public interface AccVoucherRepository extends JpaRepository<AccVoucher, Long> {

    /**
     * The idempotency lookup (§5.4). Backed by {@code uk_vch_idem}, so this is a
     * unique index probe rather than a scan.
     */
    Optional<AccVoucher> findByIdempotencyKey(String idempotencyKey);

    /**
     * Whether the ledger has anything in it besides the opening journal
     * (endpoint 18's 422, design-ledger-api.md §1.5): "the opening journal must
     * be the ledger's first entry; posting it after trading has begun would
     * double-count whatever came first."
     */
    boolean existsBySourceTypeNot(String sourceType);

    /**
     * The one {@code OPENING} voucher, if it exists (§1.5's 409). Ordered and
     * taking the first rather than a bare {@code findBySourceType} returning
     * {@code Optional}, so a defect that let a second one through fails a test
     * on the extra row rather than throwing
     * {@code IncorrectResultSizeDataAccessException} from this lookup instead.
     */
    Optional<AccVoucher> findFirstBySourceTypeOrderByVoucherId(String sourceType);
}
