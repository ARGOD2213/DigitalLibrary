package com.digitallibrary.controller;

import com.digitallibrary.storage.LocalFileStorageService;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Serves files saved by LocalFileStorageService (local/dev storage). Public on purpose:
 * file names contain a random UUID, and paid content is served via pre-signed S3 URLs.
 */
@RestController
@RequestMapping("/api/files")
public class FileController {

    private final LocalFileStorageService localFileStorageService;

    public FileController(LocalFileStorageService localFileStorageService) {
        this.localFileStorageService = localFileStorageService;
    }

    @GetMapping("/{fileName}")
    public ResponseEntity<Resource> getFile(@PathVariable String fileName) throws MalformedURLException {
        Path root = localFileStorageService.getStoragePath();
        Path filePath = root.resolve(fileName).normalize();
        // Path-traversal guard: never serve anything outside the storage folder.
        if (!filePath.startsWith(root) || filePath.equals(root) || !Files.isRegularFile(filePath)) {
            return ResponseEntity.notFound().build();
        }
        Resource resource = new UrlResource(filePath.toUri());
        if (!resource.exists()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(resource);
    }
}
