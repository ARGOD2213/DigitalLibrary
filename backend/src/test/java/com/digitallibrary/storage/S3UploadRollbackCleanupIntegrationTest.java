package com.digitallibrary.storage;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.dto.BookRequest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.exception.DuplicateResourceException;
import com.digitallibrary.service.BookService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Real S3 code path (aws.mock-enabled=false) with a mocked S3Client: an object uploaded
 * inside a transaction that later rolls back is deleted again; on commit it stays.
 */
@TestPropertySource(properties = "aws.mock-enabled=false")
class S3UploadRollbackCleanupIntegrationTest extends BaseIntegrationTest {

    @MockitoBean
    private S3Client s3Client;

    @MockitoBean
    private S3Presigner s3Presigner;

    @Autowired
    private BookService bookService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void bookSaveFailsAfterUpload_uploadedObjectIsDeleted() {
        AppUser admin = createUser("s3-fail@example.com", "ROLE_ADMIN");
        BookRequest invalid = bookRequest(null);   // books.title is NOT NULL -> the insert fails

        assertThatThrownBy(() -> bookService.uploadPartnerContent(invalid, pdf(), admin.getEmail()))
                .isInstanceOf(RuntimeException.class);

        String uploadedKey = uploadedKey();
        ArgumentCaptor<DeleteObjectRequest> deleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3Client).deleteObject(deleted.capture());
        assertThat(deleted.getValue().key()).isEqualTo(uploadedKey);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM books", Integer.class)).isZero();
    }

    @Test
    void outerTransactionRollsBack_uploadedObjectIsDeleted() {
        AppUser admin = createUser("s3-rollback@example.com", "ROLE_ADMIN");

        transactionTemplate.executeWithoutResult(status -> {
            bookService.uploadPartnerContent(bookRequest("Rolled Back Book"), pdf(), admin.getEmail());
            status.setRollbackOnly();
        });

        ArgumentCaptor<DeleteObjectRequest> deleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3Client).deleteObject(deleted.capture());
        assertThat(deleted.getValue().key()).isEqualTo(uploadedKey());
    }

    @Test
    void bookSaved_uploadedObjectIsKept() {
        AppUser admin = createUser("s3-ok@example.com", "ROLE_ADMIN");

        bookService.uploadPartnerContent(bookRequest("Saved Book"), pdf(), admin.getEmail());

        uploadedKey();
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM books", Integer.class)).isEqualTo(1);
    }

    @Test
    void zipBundleWithADuplicateIsbn_bothUploadedFilesAreDeleted() throws IOException {
        AppUser admin = createUser("s3-zip@example.com", "ROLE_ADMIN");
        Book existing = createBook("Existing", "Technology", true);
        existing.setIsbn("978-0000000001");
        bookRepository.save(existing);

        // The ZIP is extracted and uploaded first; the ISBN check after it fails -> rollback.
        MockMultipartFile bundle = zip(
                "{\"title\":\"Copy\",\"isbn\":\"978-0000000001\"}");
        assertThatThrownBy(() -> bookService.uploadZipBundle(bundle, admin.getEmail()))
                .isInstanceOf(DuplicateResourceException.class);

        ArgumentCaptor<PutObjectRequest> put = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client, times(2)).putObject(put.capture(), any(RequestBody.class));
        ArgumentCaptor<DeleteObjectRequest> deleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3Client, times(2)).deleteObject(deleted.capture());

        List<String> uploadedKeys = put.getAllValues().stream().map(PutObjectRequest::key).toList();
        List<String> deletedKeys = deleted.getAllValues().stream().map(DeleteObjectRequest::key).toList();
        assertThat(deletedKeys).containsExactlyInAnyOrderElementsOf(uploadedKeys);
    }

    /** Checks that exactly one object was uploaded and returns its key. */
    private String uploadedKey() {
        ArgumentCaptor<PutObjectRequest> put = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client).putObject(put.capture(), any(RequestBody.class));
        return put.getValue().key();
    }

    private BookRequest bookRequest(String title) {
        BookRequest request = new BookRequest();
        request.setTitle(title);
        request.setAuthor("Test Author");
        request.setCategory("Technology");
        request.setPrice(new BigDecimal("10.00"));
        return request;
    }

    private static MockMultipartFile zip(String metadataJson) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            addEntry(zip, "metadata.json", metadataJson);
            addEntry(zip, "cover.png", "png-bytes");
            addEntry(zip, "book.pdf", "%PDF-1.4 test");
        }
        return new MockMultipartFile("file", "bundle.zip", "application/zip", bytes.toByteArray());
    }

    private static void addEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private MockMultipartFile pdf() {
        return new MockMultipartFile("file", "book.pdf", "application/pdf", "%PDF-1.4 test".getBytes());
    }
}
