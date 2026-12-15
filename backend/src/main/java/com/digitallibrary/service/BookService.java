package com.digitallibrary.service;

import com.digitallibrary.dto.BookRequest;
import com.digitallibrary.dto.BookResponse;
import com.digitallibrary.dto.PageResponse;
import org.springframework.web.multipart.MultipartFile;

public interface BookService {
    BookResponse addBook(BookRequest bookRequest, String actorEmail);
    PageResponse<BookResponse> getAllBooks(int page, int size, String sortBy, String sortDirection);
    PageResponse<BookResponse> searchBooks(String keyword, int page, int size);
    /** Drafts are visible only to admins and their owner; {@code viewerEmail} may be null (anonymous). */
    BookResponse getBookById(Long id, String viewerEmail);
    BookResponse updateBook(Long id, BookRequest bookRequest, String actorEmail);
    void deleteBook(Long id);
    BookResponse publishBook(Long id, String actorEmail);
    BookResponse unpublishBook(Long id, String actorEmail);
    BookResponse uploadPartnerContent(BookRequest bookRequest, MultipartFile file, String uploaderEmail);
    BookResponse uploadZipBundle(MultipartFile zipFile, String uploaderEmail);
    String getPresignedAccessUrl(Long bookId, String actorEmail);
}
