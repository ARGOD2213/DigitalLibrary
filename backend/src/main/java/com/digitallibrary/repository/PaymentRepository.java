package com.digitallibrary.repository;

import com.digitallibrary.entity.Payment;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long> {
    Optional<Payment> findByTransactionId(String transactionId);

    /**
     * Locks the payment row for the duration of the webhook transaction so concurrent
     * deliveries of the same event are processed one after another; the second sees
     * the terminal status and becomes a no-op.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.transactionId = :transactionId")
    Optional<Payment> findByTransactionIdForUpdate(@Param("transactionId") String transactionId);

    Page<Payment> findByUserId(Long userId, Pageable pageable);

    /** The earlier checkout this user made with the same Idempotency-Key, if any. */
    Optional<Payment> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    /** This user's non-failed payments for the same cart created after {@code since}, newest first. */
    @Query("SELECT p FROM Payment p WHERE p.user.id = :userId AND p.cartFingerprint = :cartFingerprint"
            + " AND p.status <> 'FAILED' AND p.createdAt > :since ORDER BY p.createdAt DESC")
    List<Payment> findRecentSameCart(@Param("userId") Long userId,
                                     @Param("cartFingerprint") String cartFingerprint,
                                     @Param("since") LocalDateTime since);
}
