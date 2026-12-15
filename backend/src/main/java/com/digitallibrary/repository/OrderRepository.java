package com.digitallibrary.repository;

import com.digitallibrary.entity.Order;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {
    Optional<Order> findByOrderNumber(String orderNumber);
    Page<Order> findByUserId(Long userId, Pageable pageable);

    /** True if the user has a PAID order containing the book (purchase entitlement). */
    @org.springframework.data.jpa.repository.Query(
            "SELECT COUNT(i) > 0 FROM OrderItem i WHERE i.order.user.id = :userId "
                    + "AND i.book.id = :bookId AND i.order.status = 'PAID'")
    boolean hasPaidFor(@org.springframework.data.repository.query.Param("userId") Long userId,
                       @org.springframework.data.repository.query.Param("bookId") Long bookId);
}
