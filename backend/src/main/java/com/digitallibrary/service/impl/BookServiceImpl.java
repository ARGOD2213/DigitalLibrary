package com.digitallibrary.service.impl;

import com.digitallibrary.dto.BookRequest;
import com.digitallibrary.dto.BookResponse;
import com.digitallibrary.dto.PageResponse;
import com.digitallibrary.dto.ZipContents;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.enums.UserRole;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.exception.ForbiddenException;
import com.digitallibrary.exception.DuplicateResourceException;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.BookRepository;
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

@Service
public class BookServiceImpl implements BookService {

    private static final Logger log = LoggerFactory.getLogger(BookServiceImpl.class);

    private final BookRepository bookRepository;
    private final AppUserRepository appUserRepository;
    private final FileStorageService fileStorageService;
    private final ZipProcessingService zipProcessingService;
    private final AwsS3Service awsS3Service;
    private final VendorProfileRepository vendorProfileRepository;
    private final com.digitallibrary.repository.OrderRepository orderRepository;
    private final com.digitallibrary.repository.UserSubscriptionRepository userSubscriptionRepository;

    /** Cache of public catalog pages; every write below evicts it. */
    public static final String CATALOG_CACHE = "bookCatalog";

    public BookServiceImpl(BookRepository bookRepository,
                           AppUserRepository appUserRepository,
                           FileStorageService fileStorageService,
                           ZipProcessingService zipProcessingService,
                           AwsS3Service awsS3Service,
                           VendorProfileRepository vendorProfileRepository,
                           com.digitallibrary.repository.OrderRepository orderRepository,
                           com.digitallibrary.repository.UserSubscriptionRepository userSubscriptionRepository) {
        this.vendorProfileRepository = vendorProfileRepository;
        this.orderRepository = orderRepository;
        this.userSubscriptionRepository = userSubscriptionRepository;
        this.bookRepository = bookRepository;
        this.appUserRepository = appUserRepository;
        this.fileStorageService = fileStorageService;
        this.zipProcessingService = zipProcessingService;
        this.awsS3Service = awsS3Service;
    }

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
        return BookResponse.fromEntity(bookRepository.save(book));
    }

    @Override
    @Cacheable(cacheNames = CATALOG_CACHE,
            key = "#page + ':' + #size + ':' + #sortBy + ':' + #sortDirection")
    public PageResponse<BookResponse> getAllBooks(int page, int size, String sortBy, String sortDirection) {
        Sort.Direction direction = "desc".equalsIgnoreCase(sortDirection) ? Sort.Direction.DESC : Sort.Direction.ASC;
        Pageable pageable = PageRequest.of(page, size, Sort.by(direction, resolveSortField(sortBy)));
        Page<BookResponse> books = bookRepository
                .findByDeletedAtIsNullAndPublishedTrue(pageable)
                .map(BookResponse::fromEntity);
        return PageResponse.fromPage(books);
    }

    @Override
    public PageResponse<BookResponse> searchBooks(String keyword, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "title"));
        if (keyword == null || keyword.isBlank()) {
            return getAllBooks(page, size, "title", "asc");
        }
        Page<BookResponse> books = bookRepository.searchBooks(keyword, pageable).map(BookResponse::fromEntity);
        return PageResponse.fromPage(books);
    }

    @Override
    @Transactional
    public BookResponse getBookById(Long id, String viewerEmail) {
        Book book = findBookOrThrow(id);
        if (!book.isPublished() && !canSeeDraft(book, viewerEmail)) {
            // 404 rather than 403: do not reveal that an unpublished title exists.
            throw new ResourceNotFoundException("Book not found with id: " + id);
        }
        bookRepository.incrementViewCount(id);
        BookResponse response = BookResponse.fromEntity(book);
        response.setViewCount(book.getViewCount() + 1);
        return response;
    }

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse updateBook(Long id, BookRequest bookRequest, String actorEmail) {
        Book existingBook = findBookOrThrow(id);
        assertCanModify(existingBook, findActor(actorEmail));
        checkDuplicateIsbn(bookRequest.getIsbn(), id);
        applyEditableFields(existingBook, bookRequest);
        return BookResponse.fromEntity(bookRepository.save(existingBook));
    }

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

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse uploadPartnerContent(BookRequest bookRequest, MultipartFile file, String uploaderEmail) {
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

    @Override
    @Transactional
    @CacheEvict(cacheNames = CATALOG_CACHE, allEntries = true)
    public BookResponse uploadZipBundle(MultipartFile zipFile, String uploaderEmail) {
        ZipContents zipContents = zipProcessingService.processZipFile(zipFile);
        AppUser uploader = findActor(uploaderEmail);

        Map<String, Object> meta = zipContents.getMetadata();

        String title = meta.containsKey("title") ? meta.get("title").toString() :
                zipFile.getOriginalFilename().replace(".zip", "");
        String author = meta.containsKey("author") ? meta.get("author").toString() : "Unknown Author";
        String category = meta.containsKey("category") ? meta.get("category").toString() : "General";
        String isbn = meta.containsKey("isbn") ? meta.get("isbn").toString() : null;
        String description = meta.containsKey("description") ? meta.get("description").toString() : "Uploaded via ZIP bundle";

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

        if (meta.containsKey("price")) {
            try {
                book.setPrice(new BigDecimal(meta.get("price").toString()));
            } catch (Exception ignored) {}
        }

        Book savedBook = bookRepository.save(book);
        log.info("Successfully created book id={} from ZIP bundle upload", savedBook.getId());
        return BookResponse.fromEntity(savedBook);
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

    private static final int PRESIGNED_URL_MINUTES = 60;

    private boolean isEntitled(Book book, AppUser actor) {
        if (book.isFree() || book.getPrice() == null || book.getPrice().signum() == 0) {
            return true;
        }
        if (actor.getRole() == UserRole.ROLE_ADMIN || actor.getId().equals(book.getUploadedByUserId())) {
            return true;
        }
        return orderRepository.hasPaidFor(actor.getId(), book.getId())
                || userSubscriptionRepository.findByUserIdAndStatus(actor.getId(), "ACTIVE")
                        .filter(sub -> sub.getEndDate() != null && sub.getEndDate().isAfter(LocalDateTime.now()))
                        .isPresent();
    }

    private boolean canSeeDraft(Book book, String viewerEmail) {
        if (viewerEmail == null) {
            return false;
        }
        return appUserRepository.findByEmail(viewerEmail)
                .map(u -> u.getRole() == UserRole.ROLE_ADMIN || u.getId().equals(book.getUploadedByUserId())
                        || (book.getVendorProfile() != null && book.getVendorProfile().getUser() != null
                            && u.getId().equals(book.getVendorProfile().getUser().getId())))
                .orElse(false);
    }

    private AppUser findActor(String email) {
        return appUserRepository.findByEmail(email)
                .orElseThrow(() -> new AuthenticationException("Authenticated account not found"));
    }

    /** Records who owns a new book; a vendor's books are also linked to their vendor profile. */
    private void assignOwner(Book book, AppUser owner) {
        book.setUploadedByUserId(owner.getId());
        if (owner.getRole() == UserRole.ROLE_VENDOR) {
            vendorProfileRepository.findByUserId(owner.getId()).ifPresent(book::setVendorProfile);
        }
    }

    /**
     * Object-level authorisation: the URL rules only say "vendors may edit books";
     * this enforces "a vendor may edit only their own books". Admins may edit any.
     */
    private void assertCanModify(Book book, AppUser actor) {
        if (actor.getRole() == UserRole.ROLE_ADMIN) {
            return;
        }
        boolean uploader = actor.getId().equals(book.getUploadedByUserId());
        boolean vendorOwner = book.getVendorProfile() != null
                && book.getVendorProfile().getUser() != null
                && actor.getId().equals(book.getVendorProfile().getUser().getId());
        if (!uploader && !vendorOwner) {
            log.warn("User id={} denied modification of book id={} owned by user id={}",
                    actor.getId(), book.getId(), book.getUploadedByUserId());
            throw new ForbiddenException("You can only modify books you own");
        }
    }

    private Book findBookOrThrow(Long id) {
        return bookRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new ResourceNotFoundException("Book not found with id: " + id));
    }

    private void checkDuplicateIsbn(String isbn, Long excludeId) {
        if (isbn == null || isbn.isBlank()) return;
        bookRepository.findByIsbn(isbn)
                .filter(book -> excludeId == null || !book.getId().equals(excludeId))
                .ifPresent(book -> {
                    throw new DuplicateResourceException("A book with ISBN '" + isbn + "' already exists");
                });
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
