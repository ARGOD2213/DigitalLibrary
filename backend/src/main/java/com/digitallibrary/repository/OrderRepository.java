package com.digitallibrary.repository;

import com.digitallibrary.entity.Order;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {

    /** True if the user has a PAID order containing the book (purchase entitlement). */
    @Query("SELECT COUNT(i) > 0 FROM OrderItem i "
            + "WHERE i.order.user.id = :userId AND i.book.id = :bookId AND i.order.status = 'PAID'")
    boolean hasPaidFor(@Param("userId") Long userId, @Param("bookId") Long bookId);
}
