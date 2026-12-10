package com.cloudstorage.dto;

import com.cloudstorage.model.SharePermission;
import java.time.OffsetDateTime;
import java.util.UUID;

public record FileShareResponse(
        UUID id,
        UUID fileId,
        String recipientEmail,
        String recipientDisplayName,
        SharePermission permission,
        OffsetDateTime createdAt) {
}
