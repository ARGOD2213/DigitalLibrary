package com.digitallibrary.repository;

import com.digitallibrary.entity.Book;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface BookRepository extends JpaRepository<Book, Long> {

    /** Public catalog: published books that are not soft-deleted. */
    Page<Book> findByDeletedAtIsNullAndPublishedTrue(Pageable pageable);

    /** Any book that is not soft-deleted (drafts included; callers check visibility). */
    Optional<Book> findByIdAndDeletedAtIsNull(Long id);

    /**
     * Same as {@link #findByIdAndDeletedAtIsNull} but locks the book row (SELECT ... FOR UPDATE)
     * until the transaction ends. Used when a review changes, so two reviews of the same book
     * recalculate the average one after another and the second one sees the first.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Book b WHERE b.id = :id AND b.deletedAt IS NULL")
    Optional<Book> findByIdForUpdate(@Param("id") Long id);

    /**
     * Atomic in-database increment ("view_count = view_count + 1"): no lost updates when
     * many readers open the same book at once, unlike read-modify-write in Java.
     */
    @Modifying
    @Query("UPDATE Book b SET b.viewCount = b.viewCount + 1 WHERE b.id = :id")
    int incrementViewCount(@Param("id") Long id);

    /** Atomic in-database increment used when an order is paid. */
    @Modifying
    @Query("UPDATE Book b SET b.totalSales = b.totalSales + 1 WHERE b.id = :id")
    int incrementTotalSales(@Param("id") Long id);

    /**
     * Case-insensitive LIKE search over title, author, category, ISBN and tags.
     * Public endpoint, so only published, non-deleted books are returned (drafts stay hidden).
     */
    @Query("SELECT b FROM Book b WHERE b.deletedAt IS NULL AND b.published = true AND "
            + "(LOWER(b.title) LIKE LOWER(CONCAT('%', :keyword, '%')) OR "
            + " LOWER(b.authorName) LIKE LOWER(CONCAT('%', :keyword, '%')) OR "
            + " LOWER(b.categoryName) LIKE LOWER(CONCAT('%', :keyword, '%')) OR "
            + " LOWER(b.isbn) LIKE LOWER(CONCAT('%', :keyword, '%')) OR "
            + " LOWER(b.tags) LIKE LOWER(CONCAT('%', :keyword, '%')))")
    Page<Book> searchBooks(@Param("keyword") String keyword, Pageable pageable);

    /** Best sellers, used as the recommendation fallback. */
    @Query("SELECT b FROM Book b WHERE b.deletedAt IS NULL AND b.published = true ORDER BY b.totalSales DESC")
    Page<Book> findPopularBooks(Pageable pageable);

    /** A vendor's own catalog (drafts included), for GET /api/vendors/me/books. */
    Page<Book> findByVendorProfileUserEmailAndDeletedAtIsNull(String email, Pageable pageable);

    Optional<Book> findByIsbn(String isbn);

    boolean existsByIsbn(String isbn);

    /** Recommendations: published books in one category, best rated first. */
    @Query("SELECT b FROM Book b WHERE b.deletedAt IS NULL AND b.published = true "
            + "AND LOWER(b.categoryName) = LOWER(:category) ORDER BY b.averageRating DESC NULLS LAST")
    Page<Book> findRecommendedByCategory(@Param("category") String category, Pageable pageable);
}
