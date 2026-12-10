package com.cloudstorage.service;

import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.dto.SharedByMeFile;
import com.cloudstorage.dto.SharedFileResponse;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.FileRecord;
import com.cloudstorage.model.FileShareRecord;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.repository.DatabaseConstraints;
import com.cloudstorage.repository.FileShareRepository;
import com.cloudstorage.repository.UserRepository;
import com.cloudstorage.repository.entity.UserEntity;
import com.cloudstorage.service.FileAccessService.FileOperation;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class FileSharingService {
    private final FileAccessService fileAccess;
    private final FileShareRepository shares;
    private final UserRepository users;
    private final TransactionTemplate transactions;

    @Autowired
    public FileSharingService(FileAccessService fileAccess,
                              FileShareRepository shares,
                              UserRepository users,
                              TransactionTemplate transactions) {
        this.fileAccess = fileAccess;
        this.shares = shares;
        this.users = users;
        this.transactions = transactions;
    }

    public FileShareResponse shareFile(UUID fileId, String recipientEmail, UUID authenticatedUserId) {
        return shareFile(fileId, recipientEmail, SharePermission.VIEW, authenticatedUserId);
    }

    public FileShareResponse shareFile(UUID fileId, String recipientEmail, SharePermission permission,
                                       UUID authenticatedUserId) {
        if (recipientEmail == null || recipientEmail.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request");
        }
        if (permission == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_share_permission");
        }
        String normalizedEmail = AuthService.normalizeEmail(recipientEmail);
        try {
            return transactions.execute(status -> {
                FileRecord file = fileAccess.requireAccessForUpdate(
                        fileId, authenticatedUserId, FileOperation.MANAGE_SHARING);
                UserEntity recipient = users.findByNormalizedEmail(normalizedEmail)
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "share_recipient_not_found"));
                if (recipient.getId().equals(file.ownerId())) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "cannot_share_with_self");
                }
                if (shares.findByFileIdAndRecipientUserId(fileId, recipient.getId()).isPresent()) {
                    throw new ApiException(HttpStatus.CONFLICT, "file_already_shared");
                }
                FileShareRecord created = shares.create(new FileShareRecord(
                        UUID.randomUUID(), fileId, recipient.getId(), permission, null));
                return new FileShareResponse(created.id(), created.fileId(), recipient.email(),
                        recipient.displayName(), created.permission(), created.createdAt());
            });
        } catch (DataIntegrityViolationException exception) {
            if (DatabaseConstraints.isUniqueViolation(exception, "unique_file_recipient")) {
                throw new ApiException(HttpStatus.CONFLICT, "file_already_shared");
            }
            throw exception;
        }
    }

    @Transactional(readOnly = true)
    public List<FileShareResponse> listFileShares(UUID fileId, UUID authenticatedUserId) {
        fileAccess.requireAccess(fileId, authenticatedUserId, FileOperation.MANAGE_SHARING);
        return shares.listForFile(fileId);
    }

    @Transactional(readOnly = true)
    public List<SharedFileResponse> listFilesSharedWithMe(UUID authenticatedUserId) {
        return shares.listSharedWithUser(authenticatedUserId);
    }

    @Transactional(readOnly = true)
    public Page<SharedFileResponse> listFilesSharedWithMe(UUID userId, Pageable pageable) {
        return shares.listSharedWithUser(userId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<SharedByMeFile> listFilesSharedByMe(UUID ownerId, Pageable pageable) {
        return shares.listSharedByOwner(ownerId, pageable);
    }

    public FileShareResponse updateSharePermission(UUID fileId, UUID shareId, SharePermission permission,
                                                   UUID authenticatedUserId) {
        if (permission == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_share_permission");
        }
        return transactions.execute(status -> {
            fileAccess.requireAccessForUpdate(fileId, authenticatedUserId, FileOperation.MANAGE_SHARING);
            if (shares.updatePermission(shareId, fileId, permission) != 1) {
                throw new ApiException(HttpStatus.NOT_FOUND, "file_share_not_found");
            }
            return shares.findResponse(shareId, fileId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "file_share_not_found"));
        });
    }

    public void revokeShare(UUID fileId, UUID shareId, UUID authenticatedUserId) {
        transactions.executeWithoutResult(status -> {
            fileAccess.requireAccessForUpdate(fileId, authenticatedUserId, FileOperation.MANAGE_SHARING);
            if (shares.deleteByIdAndFileId(shareId, fileId) != 1) {
                throw new ApiException(HttpStatus.NOT_FOUND, "file_share_not_found");
            }
        });
    }
}
