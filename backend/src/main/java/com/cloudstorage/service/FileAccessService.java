package com.cloudstorage.service;

import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.FileRecord;
import com.cloudstorage.model.FileShareRecord;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.repository.FileRepository;
import com.cloudstorage.repository.FileShareRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class FileAccessService {
    private final FileRepository files;
    private final FileShareRepository shares;

    @Autowired
    public FileAccessService(FileRepository files, FileShareRepository shares) {
        this.files = files;
        this.shares = shares;
    }

    public boolean isOwner(UUID userId, UUID fileId) {
        return files.findReady(fileId)
                .map(file -> file.ownerId().equals(userId))
                .orElse(false);
    }

    public boolean canReadFile(UUID userId, UUID fileId) {
        return isAllowed(userId, fileId, FileOperation.READ_FILE);
    }

    public boolean canCreateVersion(UUID userId, UUID fileId) {
        return isAllowed(userId, fileId, FileOperation.CREATE_VERSION);
    }

    public boolean canRestoreVersion(UUID userId, UUID fileId) {
        return isAllowed(userId, fileId, FileOperation.RESTORE_VERSION);
    }

    public boolean canManageSharing(UUID userId, UUID fileId) {
        return isAllowed(userId, fileId, FileOperation.MANAGE_SHARING);
    }

    public boolean isAllowed(UUID userId, UUID fileId, FileOperation operation) {
        Optional<FileRecord> file = files.findReady(fileId);
        if (file.isEmpty()) {
            return false;
        }
        return isAllowed(file.get(), userId, operation);
    }

    public FileRecord requireAccess(UUID fileId, UUID userId, FileOperation operation) {
        FileRecord file = files.findReady(fileId).orElseThrow(FileAccessService::fileNotFound);
        enforce(file, userId, operation);
        return file;
    }

    public FileRecord requireAccessForUpdate(UUID fileId, UUID userId, FileOperation operation) {
        FileRecord file = files.findReadyForUpdate(fileId).orElseThrow(FileAccessService::fileNotFound);
        enforce(file, userId, operation);
        return file;
    }

    public EffectiveAccess resolveReadAccess(UUID fileId, UUID userId) {
        FileRecord file = files.findReady(fileId).orElseThrow(FileAccessService::fileNotFound);
        if (file.ownerId().equals(userId)) {
            return new EffectiveAccess(file, "OWNER", true, true);
        }
        FileShareRecord share = shares.findShare(file.id(), userId)
                .orElseThrow(FileAccessService::fileNotFound);
        boolean canEdit = permits(share.permission(), FileOperation.CREATE_VERSION);
        boolean canRestore = permits(share.permission(), FileOperation.RESTORE_VERSION);
        return new EffectiveAccess(file, share.permission().name(), canEdit, canRestore);
    }

    private boolean isAllowed(FileRecord file, UUID userId, FileOperation operation) {
        if (file.ownerId().equals(userId)) {
            return true;
        }
        return shares.findShare(file.id(), userId)
                .map(share -> permits(share.permission(), operation))
                .orElse(false);
    }

    private void enforce(FileRecord file, UUID userId, FileOperation operation) {
        if (file.ownerId().equals(userId)) {
            return;
        }
        Optional<FileShareRecord> share = shares.findShare(file.id(), userId);
        if (share.isEmpty()) {
            throw fileNotFound();
        }
        if (!permits(share.get().permission(), operation)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden");
        }
    }

    private boolean permits(SharePermission permission, FileOperation operation) {
        return switch (operation) {
            case READ_FILE -> permission == SharePermission.VIEW || permission == SharePermission.EDIT;
            case CREATE_VERSION, RESTORE_VERSION -> permission == SharePermission.EDIT;
            case RENAME_FILE, MOVE_FILE, DELETE_FILE, MANAGE_SHARING -> false;
        };
    }

    private static ApiException fileNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "file_not_found");
    }

    public record EffectiveAccess(FileRecord file, String role, boolean canCreateVersion,
                                  boolean canRestoreVersion) {
    }

    public enum FileOperation {
        READ_FILE,
        CREATE_VERSION,
        RESTORE_VERSION,
        RENAME_FILE,
        MOVE_FILE,
        DELETE_FILE,
        MANAGE_SHARING
    }
}
