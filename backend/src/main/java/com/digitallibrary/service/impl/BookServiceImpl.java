package com.digitallibrary.service.impl;

import com.digitallibrary.dto.BookRequest;
import com.digitallibrary.dto.BookResponse;
import com.digitallibrary.dto.PageResponse;
import com.digitallibrary.dto.ZipContents;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.UserSubscription;
import com.digitallibrary.entity.VendorProfile;
import com.digitallibrary.enums.UserRole;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.exception.ForbiddenException;
import com.digitallibrary.exception.DuplicateResourceException;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.BookRepository;
import com.digitallibrary.repository.OrderRepository;
import com.digitallibrary.repository.UserSubscriptionRepository;
import com.digitallibrary.repository.VendorProfileRepository;
import com.digitallibrary.service.AwsS3Service;
import com.digitallibrary.service.BookService;
import com.digitallibrary.service.ZipProcessingService;
import com.digitallibrary.storage.FileStorageService;
import com.digitallibrary.storage.StoredFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

/**
 * Catalog logic: create / read / update / delete books, uploads, and the
 * "who may read this file" check.
 *
 * <p>Two rules worth knowing before reading the code:
 * <ul>
 *   <li><b>Caching</b> - {@link #getAllBooks} is cached in {@value #CATALOG_CACHE}.
 *       Every method that changes a book evicts the whole cache, so readers never
 *       see a deleted or unpublished book for longer than the current request.</li>
 *   <li><b>Ownership</b> - URL rules only say "vendors may edit books".
 *       {@link #assertCanModify} adds "a vendor may edit only their own books".</li>
 * </ul>
 */
@Service
public class BookServiceImpl implements BookService {

    private static final Logger log = LoggerFactory.getLogger(BookServiceImpl.class);

    /** Cache of public catalog pages; every write below evicts it. */
    public static final String CATALOG_CACHE = "bookCatalog";

    /** How long a pre-signed download link for a book file stays valid. */
    private static final int PRESIGNED_URL_MINUTES = 60;

    private final BookRepository bookRepository;
    private final AppUserRepository appUserRepository;
    private final VendorProfileRepository vendorProfileRepository;
    private final OrderRepository orderRepository;
    private final UserSubscriptionRepository userSubscriptionRepository;
    private final FileStorageService fileStorageService;
    private final ZipProcessingService zipProcessingService;
    private final AwsS3Service awsS3Service;

    public BookServiceImpl(BookRepository bookRepository,
                           AppUserRepository appUserRepository,
                           FileStorageService fileStorageService,
                           ZipProcessingService zipProcessingService,
                           AwsS3Service awsS3Service,
                           VendorProfileRepository vendorProfileRepository,
                           OrderRepository orderRepository,
                           UserSubscriptionRepository userSubscriptionRepository) {
        this.bookRepository = bookRepository;
        this.appUserRepository = appUserRepository;
        this.vendorProfileRepository = vendorProfileRepository;
        this.orderRepository = orderRepository;
        this.userSubscriptionRepository = userSubscriptionRepository;
        this.fileStorageService = fileStorageService;
        this.zipProcessingService = zipProcessingService;
        this.awsS3Service = awsS3Service;
    }

    // ---------------------------------------------------------------- create

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse addBook(BookRequest bookRequest, String actorEmail) {
        AppUser actor = findActor(actorEmail);
        checkDuplicateIsbn(bookRequest.getIsbn(), null);

        Book book = new Book(
                bookRequest.getTitle(),
                bookRequest.getAuthor(),
                bookRequest.getCategory(),
                bookRequest.getIsbn(),
                bookRequest.getAvailableCopies()
        );
        applyEditableFields(book, bookRequest);
        assignOwner(book, actor);

        Book savedBook = bookRepository.save(book);
        return BookResponse.fromEntity(savedBook);
    }

    // ------------------------------------------------------------------ read

    /**
     * Public catalog page. The cache key contains every argument, so page 0 sorted
     * by title and page 0 sorted by price are cached as two different entries.
     */
    @Override
    @Cacheable(cacheNames = CATALOG_CACHE,
            key = "#page + ':' + #size + ':' + #sortBy + ':' + #sortDirection")
    public PageResponse<BookResponse> getAllBooks(int page, int size, String sortBy, String sortDirection) {
        Sort.Direction direction;
        if ("desc".equalsIgnoreCase(sortDirection)) {
            direction = Sort.Direction.DESC;
        } else {
            direction = Sort.Direction.ASC;
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(direction, resolveSortField(sortBy)));

        Page<Book> books = bookRepository.findByDeletedAtIsNullAndPublishedTrue(pageable);
        return PageResponse.fromPage(books.map(BookResponse::fromEntity));
    }

    @Override
    public PageResponse<BookResponse> searchBooks(String keyword, int page, int size) {
        if (keyword == null || keyword.isBlank()) {
            return getAllBooks(page, size, "title", "asc");
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "title"));
        Page<Book> books = bookRepository.searchBooks(keyword, pageable);
        return PageResponse.fromPage(books.map(BookResponse::fromEntity));
    }

    @Override
    @Transactional
    public BookResponse getBookById(Long id, String viewerEmail) {
        Book book = findBookOrThrow(id);
        if (!book.isPublished() && !canSeeDraft(book, viewerEmail)) {
            // 404 rather than 403: do not reveal that an unpublished title exists.
            throw new ResourceNotFoundException("Book not found with id: " + id);
        }

        // Atomic "view_count = view_count + 1" in SQL: two readers opening the same
        // book at the same moment both get counted (no read-modify-write race).
        bookRepository.incrementViewCount(id);

        BookResponse response = BookResponse.fromEntity(book);
        response.setViewCount(book.getViewCount() + 1);
        return response;
    }

    /**
     * Short-lived pre-signed S3 URL, issued only to callers entitled to the content:
     * free books, admins, the book's owner, buyers with a PAID order containing the
     * book, or readers with an active subscription.
     */
    @Override
    @Transactional(readOnly = true)
    public String getPresignedAccessUrl(Long bookId, String actorEmail) {
        Book book = findBookOrThrow(bookId);
        AppUser actor = findActor(actorEmail);
        if (!isEntitled(book, actor)) {
            throw new ForbiddenException("Purchase or subscribe to read this book");
        }

        String fileKey = book.getFileName();
        if (fileKey == null || fileKey.isBlank()) {
            throw new ResourceNotFoundException("Book has no attached digital file key");
        }
        return awsS3Service.generatePresignedUrl(fileKey, PRESIGNED_URL_MINUTES);
    }

    // ---------------------------------------------------------------- update

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse updateBook(Long id, BookRequest bookRequest, String actorEmail) {
        Book existingBook = findBookOrThrow(id);
        assertCanModify(existingBook, findActor(actorEmail));
        rejectStaleVersion(existingBook, bookRequest.getVersion());
        checkDuplicateIsbn(bookRequest.getIsbn(), id);

        applyEditableFields(existingBook, bookRequest);
        // saveAndFlush (not save): the UPDATE runs now, so the @Version check happens inside
        // this method and the response carries the new version number.
        return BookResponse.fromEntity(bookRepository.saveAndFlush(existingBook));
    }

    /**
     * Lost-update guard for "two vendors edit the same book": the client sends the version it
     * read. If someone saved the book since then, the numbers differ and we refuse with 409
     * instead of silently overwriting their change. The @Version column on Book then covers the
     * small window between this check and our own UPDATE. A null version skips the check
     * (older clients), which means last write wins for them.
     */
    private void rejectStaleVersion(Book book, Long clientVersion) {
        if (clientVersion != null && !clientVersion.equals(book.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(Book.class, book.getId());
        }
    }

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse publishBook(Long id, String actorEmail) {
        Book book = findBookOrThrow(id);
        assertCanModify(book, findActor(actorEmail));

        book.setPublished(true);
        book.setStatus("PUBLISHED");
        return BookResponse.fromEntity(bookRepository.save(book));
    }

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse unpublishBook(Long id, String actorEmail) {
        Book book = findBookOrThrow(id);
        assertCanModify(book, findActor(actorEmail));

        book.setPublished(false);
        book.setStatus("DRAFT");
        return BookResponse.fromEntity(bookRepository.save(book));
    }

    // ---------------------------------------------------------------- delete

    /**
     * Soft delete: the row stays (orders, reviews and commissions still point to it),
     * but deleted_at is set so every catalog query skips it.
     */
    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public void deleteBook(Long id) {
        Book book = findBookOrThrow(id);
        book.setDeletedAt(LocalDateTime.now());
        book.setPublished(false);
        book.setStatus("DELETED");
        bookRepository.save(book);
        log.info("Book soft-deleted: id={} title={}", id, book.getTitle());
    }

    // --------------------------------------------------------------- uploads

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse uploadPartnerContent(BookRequest bookRequest, MultipartFile file, String uploaderEmail) {
        // Check the ISBN before storing the file, so a duplicate does not leave an orphan upload.
        checkDuplicateIsbn(bookRequest.getIsbn(), null);
        AppUser uploader = findActor(uploaderEmail);
        StoredFile storedFile = fileStorageService.store(file);

        Book book = new Book();
        applyEditableFields(book, bookRequest);
        book.setFileName(storedFile.getFileName());
        book.setFileUrl(storedFile.getFileUrl());
        assignOwner(book, uploader);
        return BookResponse.fromEntity(bookRepository.save(book));
    }

    /**
     * Creates a published book from a ZIP holding metadata.json, a cover image and
     * the book file. Missing metadata fields fall back to sensible defaults.
     */
    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse uploadZipBundle(MultipartFile zipFile, String uploaderEmail) {
        ZipContents zipContents = zipProcessingService.processZipFile(zipFile);
        AppUser uploader = findActor(uploaderEmail);
        Map<String, Object> metadata = zipContents.getMetadata();

        String title = metadataValue(metadata, "title", null);
        if (title == null) {
            title = zipFile.getOriginalFilename().replace(".zip", "");
        }
        String author = metadataValue(metadata, "author", "Unknown Author");
        String category = metadataValue(metadata, "category", "General");
        String isbn = metadataValue(metadata, "isbn", null);
        String description = metadataValue(metadata, "description", "Uploaded via ZIP bundle");

        if (isbn != null) {
            checkDuplicateIsbn(isbn, null);
        }

        Book book = new Book(title, author, category, isbn, 100);
        book.setDescription(description);
        book.setFileName(zipContents.getBookFileKey());
        book.setFileUrl(zipContents.getBookFileUrl());
        book.setCoverImageUrl(zipContents.getCoverFileUrl());
        assignOwner(book, uploader);
        book.setPublished(true);
        book.setStatus("PUBLISHED");

        String price = metadataValue(metadata, "price", null);
        if (price != null) {
            try {
                book.setPrice(new BigDecimal(price));
            } catch (NumberFormatException e) {
                // A bad price in metadata.json should not fail the whole upload; keep the default price.
                log.warn("Ignoring invalid price '{}' in ZIP metadata", price);
            }
        }

        Book savedBook = bookRepository.save(book);
        log.info("Successfully created book id={} from ZIP bundle upload", savedBook.getId());
        return BookResponse.fromEntity(savedBook);
    }

    // ------------------------------------------------------- private helpers

    /** Returns metadata[key] as text, or {@code defaultValue} when the key is missing. */
    private static String metadataValue(Map<String, Object> metadata, String key, String defaultValue) {
        Object value = metadata.get(key);
        if (value == null) {
            return defaultValue;
        }
        return value.toString();
    }

    /**
     * May this user download the full book file?
     * Checked in order, cheapest first; the two database lookups run only for paid books.
     */
    private boolean isEntitled(Book book, AppUser actor) {
        boolean freeBook = book.isFree() || book.getPrice() == null || book.getPrice().signum() == 0;
        if (freeBook) {
            return true;
        }
        if (actor.getRole() == UserRole.ROLE_ADMIN) {
            return true;
        }
        if (actor.getId().equals(book.getUploadedByUserId())) {
            return true;
        }
        if (orderRepository.hasPaidFor(actor.getId(), book.getId())) {
            return true;
        }
        return hasActiveSubscription(actor);
    }

    /**
     * Status ACTIVE alone is not enough: the nightly expiry job may not have run yet,
     * so the end date is checked too.
     */
    private boolean hasActiveSubscription(AppUser actor) {
        Optional<UserSubscription> subscription =
                userSubscriptionRepository.findByUserIdAndStatus(actor.getId(), "ACTIVE");
        if (subscription.isEmpty()) {
            return false;
        }
        LocalDateTime endDate = subscription.get().getEndDate();
        return endDate != null && endDate.isAfter(LocalDateTime.now());
    }

    /** Drafts are visible to admins and to the book's owner only. */
    private boolean canSeeDraft(Book book, String viewerEmail) {
        if (viewerEmail == null) {
            return false;
        }
        Optional<AppUser> viewer = appUserRepository.findByEmail(viewerEmail);
        if (viewer.isEmpty()) {
            return false;
        }
        return viewer.get().getRole() == UserRole.ROLE_ADMIN || isOwner(book, viewer.get());
    }

    /** Owner = the user who uploaded the book, or the user behind the book's vendor profile. */
    private boolean isOwner(Book book, AppUser user) {
        if (user.getId().equals(book.getUploadedByUserId())) {
            return true;
        }
        VendorProfile vendorProfile = book.getVendorProfile();
        return vendorProfile != null
                && vendorProfile.getUser() != null
                && user.getId().equals(vendorProfile.getUser().getId());
    }

    /**
     * The JWT says who is calling; if that account no longer exists we answer 401,
     * not 404, because the problem is the caller's identity, not the book.
     */
    private AppUser findActor(String email) {
        return appUserRepository.findByEmail(email)
                .orElseThrow(() -> new AuthenticationException("Authenticated account not found"));
    }

    /** Records who owns a new book; a vendor's books are also linked to their vendor profile. */
    private void assignOwner(Book book, AppUser owner) {
        book.setUploadedByUserId(owner.getId());
        if (owner.getRole() == UserRole.ROLE_VENDOR) {
            Optional<VendorProfile> vendorProfile = vendorProfileRepository.findByUserId(owner.getId());
            if (vendorProfile.isPresent()) {
                book.setVendorProfile(vendorProfile.get());
            }
        }
    }

    /**
     * Object-level authorisation: the URL rules only say "vendors may edit books";
     * this enforces "a vendor may edit only their own books". Admins may edit any.
     * Failing this check is a 403 (we know who you are, you just may not do this).
     */
    private void assertCanModify(Book book, AppUser actor) {
        if (actor.getRole() == UserRole.ROLE_ADMIN) {
            return;
        }
        if (!isOwner(book, actor)) {
            log.warn("User id={} denied modification of book id={} owned by user id={}",
                    actor.getId(), book.getId(), book.getUploadedByUserId());
            throw new ForbiddenException("You can only modify books you own");
        }
    }

    private Book findBookOrThrow(Long id) {
        return bookRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new ResourceNotFoundException("Book not found with id: " + id));
    }

    /**
     * Friendly duplicate check that returns a clear 409 message.
     * Two requests racing with the same new ISBN can both pass this check; the partial
     * unique index uk_books_isbn (V4) then rejects the second insert, which becomes 409.
     */
    private void checkDuplicateIsbn(String isbn, Long excludeId) {
        if (isbn == null || isbn.isBlank()) {
            return;
        }
        Optional<Book> existing = bookRepository.findByIsbn(isbn);
        if (existing.isEmpty()) {
            return;
        }
        boolean sameBookBeingUpdated = excludeId != null && existing.get().getId().equals(excludeId);
        if (!sameBookBeingUpdated) {
            throw new DuplicateResourceException("A book with ISBN '" + isbn + "' already exists");
        }
    }

    private void applyEditableFields(Book book, BookRequest req) {
        book.setTitle(req.getTitle());
        book.setSubtitle(req.getSubtitle());
        book.setAuthor(req.getAuthor());
        book.setCategory(req.getCategory());
        book.setIsbn(req.getIsbn());
        book.setAvailableCopies(req.getAvailableCopies());
        if (req.getPrice() != null) book.setPrice(req.getPrice());
        book.setFree(req.isFree());
        book.setPublished(req.isPublished());
        book.setStatus(req.getStatus() != null ? req.getStatus() : "PUBLISHED");
        book.setContentType(req.getContentType());
        book.setAccessType(req.getAccessType());
        book.setDescription(req.getDescription());
        book.setPreviewText(req.getPreviewText());
        book.setPublisher(req.getPublisher());
        book.setTags(req.getTags());
        if (req.getCoverImageUrl() != null) book.setCoverImageUrl(req.getCoverImageUrl());
    }

    private String resolveSortField(String sortBy) {
        return switch (sortBy != null ? sortBy.toLowerCase() : "title") {
            case "author" -> "authorName";
            case "category" -> "categoryName";
            case "price" -> "price";
            case "rating" -> "averageRating";
            case "sales" -> "totalSales";
            case "views" -> "viewCount";
            case "createdat", "created" -> "createdAt";
            default -> "title";
        };
    }
}
