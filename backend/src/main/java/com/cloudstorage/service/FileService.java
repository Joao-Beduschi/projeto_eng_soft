package com.cloudstorage.service;

import com.cloudstorage.dto.FileResponse;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.FileRecord;
import com.cloudstorage.model.FileVersionRecord;
import com.cloudstorage.model.StoredObject;
import com.cloudstorage.repository.FileRepository;
import com.cloudstorage.repository.FileShareRepository;
import com.cloudstorage.repository.FileVersionRepository;
import com.cloudstorage.repository.FolderRepository;
import com.cloudstorage.service.FileAccessService.FileOperation;
import com.cloudstorage.validation.NameValidator;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class FileService {
    private static final Logger log = LoggerFactory.getLogger(FileService.class);
    private final FileRepository files;
    private final FileVersionRepository versions;
    private final FolderRepository folders;
    private final FileShareRepository shares;
    private final FileAccessService fileAccess;
    private final StorageService storage;
    private final TransactionTemplate transactions;
    private final long maxFileSize;

    @Autowired
    public FileService(FileRepository files,
                       FileVersionRepository versions,
                       FolderRepository folders,
                       FileShareRepository shares,
                       FileAccessService fileAccess,
                       StorageService storage,
                       TransactionTemplate transactions,
                       @Value("${app.storage.max-file-size-bytes:104857600}") long maxFileSize) {
        this.files = files;
        this.versions = versions;
        this.folders = folders;
        this.shares = shares;
        this.fileAccess = fileAccess;
        this.storage = storage;
        this.transactions = transactions;
        if (maxFileSize < 1) {
            throw new IllegalStateException("The configured maximum file size must be positive");
        }
        this.maxFileSize = maxFileSize;
    }

    public FileResponse upload(UUID ownerId, UUID folderId, MultipartFile upload) {
        if (upload == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "file_required");
        }
        String originalName = NameValidator.validate(upload.getOriginalFilename(), "file");
        long expectedSize = upload.getSize();
        if (expectedSize < 0 || expectedSize > maxFileSize) {
            throw tooLarge();
        }
        if (folderId != null && folders.findOwned(folderId, ownerId).isEmpty()) {
            throw notFound("folder");
        }

        UUID id = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID storageKey = UUID.randomUUID();
        FileRecord pending = new FileRecord(id, ownerId, folderId, originalName, storageKey,
                expectedSize, "application/octet-stream", null, "pending", null, null, null);
        FileVersionRecord pendingVersion = new FileVersionRecord(versionId, id, 1, ownerId,
                null, storageKey, expectedSize, null, null, "pending");
        transactions.executeWithoutResult(status -> {
            files.createPending(pending);
            versions.createPending(pendingVersion);
        });

        boolean storageCommitted = false;
        boolean metadataReady = false;
        try (InputStream input = upload.getInputStream()) {
            StoredObject stored = storage.store(storageKey, originalName, input, expectedSize, maxFileSize);
            storageCommitted = true;
            transactions.executeWithoutResult(status -> {
                if (versions.markReady(versionId, id, stored.sizeBytes(), stored.sha256()) != 1
                        || files.markReady(id, ownerId, versionId,
                        stored.sha256(), stored.detectedMimeType()) != 1) {
                    throw new IllegalStateException("Upload metadata could not be committed");
                }
            });
            metadataReady = true;
            return toResponse(files.findReadyOwned(id, ownerId)
                    .orElseThrow(() -> new IOException("Committed upload metadata could not be read")));
        } catch (ApiException exception) {
            if (!metadataReady) {
                cleanupFailedUpload(id, ownerId, versionId, storageKey, storageCommitted);
            }
            throw exception;
        } catch (IOException | RuntimeException exception) {
            if (!metadataReady) {
                cleanupFailedUpload(id, ownerId, versionId, storageKey, storageCommitted);
            }
            log.warn("File upload failed for metadata id {}", id, exception);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "upload_failed");
        }
    }

    public List<FileResponse> list(UUID ownerId, UUID folderId) {
        if (folderId != null && folders.findOwned(folderId, ownerId).isEmpty()) {
            throw notFound("folder");
        }
        return files.listReady(ownerId, folderId).stream().map(FileService::toResponse).toList();
    }

    public FileResponse get(UUID id, UUID userId) {
        FileRecord file = fileAccess.requireAccess(id, userId, FileOperation.READ_FILE);
        return toResponse(file, userId);
    }

    public DownloadFile openDownload(UUID id, UUID userId) {
        FileRecord file = fileAccess.requireAccess(id, userId, FileOperation.READ_FILE);
        try {
            storage.verifyReadable(file.storageKey());
            return new DownloadFile(toResponse(file, userId), file.storageKey());
        } catch (IOException exception) {
            log.error("Stored object is unavailable for file metadata id {}", id, exception);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "stored_file_unavailable");
        }
    }

    public void writeDownload(DownloadFile download, OutputStream output) throws IOException {
        try (InputStream input = storage.retrieve(download.storageKey())) {
            input.transferTo(output);
        }
    }

    public void delete(UUID id, UUID userId) {
        FileRecord deleting = transactions.execute(status -> {
            fileAccess.requireAccessForUpdate(id, userId, FileOperation.DELETE_FILE);
            FileRecord marked = files.markDeleting(id, userId).orElseThrow(() -> notFound("file"));
            shares.deleteAllForFile(id);
            return marked;
        });
        try {
            Set<UUID> storageKeys = new HashSet<>(versions.findStorageKeysForFile(id));
            storageKeys.add(deleting.storageKey());
            for (UUID storageKey : storageKeys) {
                storage.delete(storageKey);
            }
        } catch (IOException exception) {
            log.error("Could not remove stored object for file metadata id {}", id, exception);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "delete_failed");
        }
        versions.deleteAllForFile(id);
        if (files.deleteWithStatus(id, "deleting") != 1) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "delete_incomplete");
        }
    }

    @Transactional
    public FileResponse patch(UUID id, UUID userId, boolean hasName, String requestedName,
                              boolean hasFolderId, UUID folderId) {
        if (!hasName && !hasFolderId) {
            fileAccess.requireAccess(id, userId, FileOperation.RENAME_FILE);
            throw new ApiException(HttpStatus.BAD_REQUEST, "empty_patch");
        }
        if (hasName) {
            fileAccess.requireAccess(id, userId, FileOperation.RENAME_FILE);
        }
        if (hasFolderId) {
            fileAccess.requireAccess(id, userId, FileOperation.MOVE_FILE);
        }
        if (hasName) {
            String name = NameValidator.validate(requestedName, "file");
            if (files.renameReady(id, userId, name) != 1) {
                throw notFound("file");
            }
        }
        if (hasFolderId) {
            if (folderId != null && folders.findOwned(folderId, userId).isEmpty()) {
                throw notFound("folder");
            }
            if (files.moveReady(id, userId, folderId) != 1) {
                throw notFound("file");
            }
        }
        return get(id, userId);
    }

    public static FileResponse toResponse(FileRecord file) {
        return new FileResponse(file.id(), file.name(), file.sizeBytes(), file.mimeType(),
                file.sha256(), file.folderId(), file.createdAt(), file.updatedAt());
    }

    public static FileResponse toResponse(FileRecord file, UUID requesterId) {
        UUID visibleFolderId = file.ownerId().equals(requesterId) ? file.folderId() : null;
        return new FileResponse(file.id(), file.name(), file.sizeBytes(), file.mimeType(),
                file.sha256(), visibleFolderId, file.createdAt(), file.updatedAt());
    }

    private void cleanupFailedUpload(UUID id, UUID ownerId, UUID versionId,
                                     UUID storageKey, boolean storageCommitted) {
        try {
            if (files.findReadyOwned(id, ownerId).isPresent()) {
                // Preserve bytes if the database committed but the connection failed before reporting success.
                return;
            }
        } catch (RuntimeException exception) {
            log.warn("Could not determine whether upload {} committed; leaving bytes for reconciliation", id,
                    exception);
            return;
        }
        if (storageCommitted) {
            try {
                storage.delete(storageKey);
            } catch (IOException exception) {
                log.warn("Could not clean up stored bytes after failed upload {}", id, exception);
            }
        }
        try {
            versions.deletePending(versionId);
            files.deleteWithStatus(id, "pending");
        } catch (RuntimeException exception) {
            log.warn("Could not clean up pending metadata after failed upload {}", id, exception);
        }
    }

    private ApiException tooLarge() {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large");
    }

    private ApiException notFound(String resource) {
        return new ApiException(HttpStatus.NOT_FOUND, resource + "_not_found");
    }

    public record DownloadFile(FileResponse metadata, UUID storageKey) {
    }
}
