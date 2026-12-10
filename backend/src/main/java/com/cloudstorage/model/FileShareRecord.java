package com.cloudstorage.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public record FileShareRecord(
        UUID id,
        UUID fileId,
        UUID recipientUserId,
        SharePermission permission,
        OffsetDateTime createdAt) {
}
