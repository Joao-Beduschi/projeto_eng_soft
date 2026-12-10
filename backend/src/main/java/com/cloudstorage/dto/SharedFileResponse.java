package com.cloudstorage.dto;

import com.cloudstorage.model.SharePermission;
import java.time.OffsetDateTime;
import java.util.UUID;

public record SharedFileResponse(
        UUID fileId,
        String name,
        long sizeBytes,
        String mimeType,
        String sha256,
        SharePermission permission,
        String ownerEmail,
        String ownerDisplayName,
        OffsetDateTime sharedAt,
        Integer currentVersionNumber,
        OffsetDateTime updatedAt) {
}
