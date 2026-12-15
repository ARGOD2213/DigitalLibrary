package com.digitallibrary.repository;

import com.digitallibrary.entity.Otp;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface OtpRepository extends JpaRepository<Otp, Long> {

    @Query("SELECT o FROM Otp o WHERE o.target = :target AND o.type = :type AND o.used = false " +
           "AND o.expiresAt > :now ORDER BY o.createdAt DESC")
    List<Otp> findValidOtps(@Param("target") String target,
                             @Param("type") String type,
                             @Param("now") LocalDateTime now);

    /**
     * Same as {@link #findValidOtps} but locks the rows (SELECT ... FOR UPDATE) until the
     * transaction ends. Used by verify so parallel guesses are counted one after another;
     * without the lock every parallel guess read attempt_count = 0 and got its own try.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Otp o WHERE o.target = :target AND o.type = :type AND o.used = false " +
           "AND o.expiresAt > :now ORDER BY o.createdAt DESC")
    List<Otp> findValidOtpsForUpdate(@Param("target") String target,
                                     @Param("type") String type,
                                     @Param("now") LocalDateTime now);

    @Query("SELECT COUNT(o) FROM Otp o WHERE o.target = :target AND o.type = :type AND o.createdAt >= :since")
    long countRecentOtps(@Param("target") String target,
                          @Param("type") String type,
                          @Param("since") LocalDateTime since);
}
