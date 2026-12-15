package com.digitallibrary.catalog;

import com.digitallibrary.dto.ZipContents;
import com.digitallibrary.service.AwsS3Service;
import com.digitallibrary.service.impl.ZipProcessingServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for the ZIP bundle upload: what gets extracted, and the Zip Slip guard. */
class ZipProcessingServiceTest {

    private final AwsS3Service s3 = mock(AwsS3Service.class);
    private final ZipProcessingServiceImpl service = new ZipProcessingServiceImpl(s3, new ObjectMapper());

    @Test
    void bundle_readsMetadata_andUploadsCoverAndBookFile() throws IOException {
        when(s3.uploadFile(any(File.class), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(1));
        when(s3.generatePresignedUrl(anyString(), anyLong())).thenReturn("https://signed.example/url");

        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("metadata.json", "{\"title\":\"Clean Java\",\"price\":\"199\"}");
        entries.put("cover.PNG", "fake image bytes");
        entries.put("book/clean-java.pdf", "fake pdf bytes");
        entries.put("notes.docx", "ignored type");

        ZipContents contents = service.processZipFile(zip("bundle.zip", entries));

        assertThat(contents.getExtractedFilesCount()).isEqualTo(4);
        assertThat(contents.getMetadata()).containsEntry("title", "Clean Java").containsEntry("price", "199");
        assertThat(contents.getCoverFileKey()).startsWith("covers/");
        assertThat(contents.getBookFileKey()).startsWith("books/");
        assertThat(contents.getBookFileUrl()).isEqualTo("https://signed.example/url");
        verify(s3).uploadFile(any(File.class), anyString(), eq("image/png"));
        verify(s3).uploadFile(any(File.class), anyString(), eq("application/pdf"));
    }

    @Test
    void entryThatEscapesTheTempFolder_isRefused_andNothingIsWrittenOutside() throws IOException {
        String escapingName = "zip-slip-" + UUID.randomUUID() + ".txt";
        Path wouldBeWrittenAt = Path.of(System.getProperty("java.io.tmpdir")).resolve(escapingName);

        MockMultipartFile bundle = zip("evil.zip", Map.of("../" + escapingName, "owned"));

        assertThatThrownBy(() -> service.processZipFile(bundle))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("break out of target directory");
        assertThat(Files.exists(wouldBeWrittenAt)).isFalse();
        verify(s3, never()).uploadFile(any(File.class), anyString(), anyString());
    }

    @Test
    void emptyUpload_andNonZipName_areRejectedAs400Errors() {
        MockMultipartFile empty = new MockMultipartFile("file", "bundle.zip", "application/zip", new byte[0]);
        MockMultipartFile notZip = new MockMultipartFile("file", "bundle.rar", "application/octet-stream",
                "data".getBytes(StandardCharsets.UTF_8));

        // IllegalArgumentException is mapped to 400 by GlobalExceptionHandler.
        assertThatThrownBy(() -> service.processZipFile(empty)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.processZipFile(notZip)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MockMultipartFile zip(String fileName, Map<String, String> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return new MockMultipartFile("file", fileName, "application/zip", bytes.toByteArray());
    }
}
