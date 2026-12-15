package com.digitallibrary.service.impl;

import com.digitallibrary.dto.*;
import com.digitallibrary.entity.*;
import com.digitallibrary.exception.ForbiddenException;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.*;
import com.digitallibrary.service.LibraryEngagementService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class LibraryEngagementServiceImpl implements LibraryEngagementService {

    private final ReviewRepository reviewRepository;
    private final FavoriteRepository favoriteRepository;
    private final ReadingHistoryRepository readingHistoryRepository;
    private final BookRepository bookRepository;
    private final AppUserRepository appUserRepository;

    public LibraryEngagementServiceImpl(ReviewRepository reviewRepository,
                                        FavoriteRepository favoriteRepository,
                                        ReadingHistoryRepository readingHistoryRepository,
                                        BookRepository bookRepository,
                                        AppUserRepository appUserRepository) {
        this.reviewRepository = reviewRepository;
        this.favoriteRepository = favoriteRepository;
        this.readingHistoryRepository = readingHistoryRepository;
        this.bookRepository = bookRepository;
        this.appUserRepository = appUserRepository;
    }

    // ─── REVIEWS ───────────────────────────────────────────────────────────────

    /**
     * One review per user per book: posting again UPDATES the existing review instead
     * of creating a second one (an "upsert"), so a double-click cannot add two reviews.
     */
    @Override
    @Transactional
    public ReviewResponse addReview(String userEmail, Long bookId, CreateReviewRequest request) {
        AppUser user = getUser(userEmail);
        // Lock the book row first: a second review of the same book waits here until this
        // transaction commits, so its average calculation includes this review.
        Book book = bookRepository.findByIdForUpdate(bookId)
                .orElseThrow(() -> new ResourceNotFoundException("Book not found"));

        Optional<Review> existing = reviewRepository.findByUserIdAndBookId(user.getId(), bookId);
        Review review;
        if (existing.isPresent()) {
            review = existing.get();
            review.setRating(request.getRating());
            review.setComment(request.getComment());
        } else {
            review = new Review(user, book, request.getRating(), request.getComment());
        }

        Review saved = reviewRepository.save(review);
        updateBookAverageRating(book);
        return ReviewResponse.fromEntity(saved);
    }

    @Override
    public PageResponse<ReviewResponse> getBookReviews(Long bookId, int page, int size) {
        Page<Review> reviews = reviewRepository.findByBookIdAndModeratedTrue(
                bookId, PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.fromPage(reviews.map(ReviewResponse::fromEntity));
    }

    @Override
    public PageResponse<ReviewResponse> getMyReviews(String userEmail, int page, int size) {
        AppUser user = getUser(userEmail);
        Page<Review> reviews = reviewRepository.findByUserId(
                user.getId(), PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.fromPage(reviews.map(ReviewResponse::fromEntity));
    }

    @Override
    @Transactional
    public void deleteReview(String userEmail, Long reviewId) {
        AppUser user = getUser(userEmail);
        Review review = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new ResourceNotFoundException("Review not found"));
        if (!review.getUser().getId().equals(user.getId())) {
            // Ownership check: being logged in is not enough, it must be YOUR review (403 otherwise).
            throw new ForbiddenException("You can only delete your own reviews");
        }
        // Same lock as addReview, so a parallel review sees the average without this one.
        Book book = bookRepository.findByIdForUpdate(review.getBook().getId()).orElse(review.getBook());
        reviewRepository.delete(review);
        updateBookAverageRating(book);
    }

    // ─── FAVORITES ─────────────────────────────────────────────────────────────

    @Override
    @Transactional
    public void addFavorite(String userEmail, Long bookId) {
        AppUser user = getUser(userEmail);
        Book book = getBook(bookId);
        // Idempotent: favouriting twice is fine and keeps one row. The UNIQUE (user_id, book_id)
        // constraint is the real guard if two requests race past this check at the same time.
        if (!favoriteRepository.existsByUserIdAndBookId(user.getId(), bookId)) {
            favoriteRepository.save(new Favorite(user, book));
        }
    }

    @Override
    @Transactional
    public void removeFavorite(String userEmail, Long bookId) {
        AppUser user = getUser(userEmail);
        favoriteRepository.deleteByUserIdAndBookId(user.getId(), bookId);
    }

    @Override
    public PageResponse<BookResponse> getMyFavorites(String userEmail, int page, int size) {
        AppUser user = getUser(userEmail);
        Page<Favorite> favorites = favoriteRepository.findByUserId(
                user.getId(), PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.fromPage(favorites.map(favorite -> BookResponse.fromEntity(favorite.getBook())));
    }

    @Override
    public boolean isFavorite(String userEmail, Long bookId) {
        AppUser user = getUser(userEmail);
        return favoriteRepository.existsByUserIdAndBookId(user.getId(), bookId);
    }

    // ─── READING HISTORY ───────────────────────────────────────────────────────

    @Override
    @Transactional
    public ReadingHistoryResponse updateReadingProgress(String userEmail, Long bookId, int lastPage, BigDecimal progress) {
        AppUser user = getUser(userEmail);
        Book book = getBook(bookId);

        // One row per (user, book), enforced by UNIQUE uk_user_book_history: update it if it exists.
        Optional<ReadingHistory> existing = readingHistoryRepository.findByUserIdAndBookId(user.getId(), bookId);
        ReadingHistory history;
        boolean firstTimeReading;
        if (existing.isPresent()) {
            history = existing.get();
            firstTimeReading = false;
        } else {
            history = new ReadingHistory(user, book, lastPage, progress);
            firstTimeReading = true;
        }

        history.setLastPageRead(lastPage);
        history.setProgressPercentage(progress);
        history.setLastReadAt(LocalDateTime.now());

        if (firstTimeReading) {
            // Atomic SQL increment, not book.setViewCount(old + 1): concurrent first reads all count.
            bookRepository.incrementViewCount(bookId);
        }

        ReadingHistory saved = readingHistoryRepository.save(history);
        return ReadingHistoryResponse.fromEntity(saved);
    }

    @Override
    public PageResponse<ReadingHistoryResponse> getMyReadingHistory(String userEmail, int page, int size) {
        AppUser user = getUser(userEmail);
        Page<ReadingHistory> history = readingHistoryRepository.findByUserIdOrderByLastReadAtDesc(
                user.getId(), PageRequest.of(page, size));
        return PageResponse.fromPage(history.map(ReadingHistoryResponse::fromEntity));
    }

    // ─── RECOMMENDATIONS ────────────────────────────────────────────────────────

    /**
     * Simple content-based recommendation: take a category the user has read and return
     * the best-rated published books in it. No history (or nothing found) = most sold books.
     */
    @Override
    public List<BookResponse> getRecommendations(String userEmail, int limit) {
        AppUser user = getUser(userEmail);
        List<String> readCategories = readingHistoryRepository.findReadCategoriesByUserId(user.getId());

        if (readCategories.isEmpty()) {
            return toBookResponses(bookRepository.findPopularBooks(PageRequest.of(0, limit)).getContent());
        }

        String primaryCategory = readCategories.get(0);
        Page<Book> recommendations = bookRepository.findRecommendedByCategory(primaryCategory, PageRequest.of(0, limit));
        if (recommendations.isEmpty()) {
            return toBookResponses(bookRepository.findPopularBooks(PageRequest.of(0, limit)).getContent());
        }
        return toBookResponses(recommendations.getContent());
    }

    // ─── HELPERS ───────────────────────────────────────────────────────────────

    private AppUser getUser(String email) {
        return appUserRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
    }

    private Book getBook(Long bookId) {
        return bookRepository.findByIdAndDeletedAtIsNull(bookId)
                .orElseThrow(() -> new ResourceNotFoundException("Book not found"));
    }

    private List<BookResponse> toBookResponses(List<Book> books) {
        List<BookResponse> responses = new ArrayList<>();
        for (Book book : books) {
            responses.add(BookResponse.fromEntity(book));
        }
        return responses;
    }

    /** Recomputes the average with SQL AVG() over moderated reviews and stores it on the book. */
    private void updateBookAverageRating(Book book) {
        Double average = reviewRepository.getAverageRatingByBookId(book.getId());
        if (average == null) {
            // No reviews left (the last one was deleted): show 0 instead of the old average.
            book.setAverageRating(BigDecimal.ZERO);
        } else {
            book.setAverageRating(BigDecimal.valueOf(average));
        }
        bookRepository.save(book);
    }
}
