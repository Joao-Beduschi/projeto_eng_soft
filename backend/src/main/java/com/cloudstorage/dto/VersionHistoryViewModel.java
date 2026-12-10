package com.cloudstorage.dto;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

public record VersionHistoryViewModel(
        UUID fileId,
        String fileName,
        UUID folderId,
        String effectiveRole,
        int currentVersionNumber,
        String currentEtag,
        boolean canUploadVersion,
        boolean canRestoreVersion,
        int page,
        int pageSize,
        long totalVersions,
        int totalPages,
        List<VersionItem> versions) {

    public record VersionRow(
            UUID id,
            int versionNumber,
            UUID authorUserId,
            String authorDisplayName,
            String authorEmail,
            Instant createdAt,
            long sizeBytes,
            String sha256,
            String changeMessage) {
    }

    public record VersionItem(
            UUID id,
            int versionNumber,
            UUID authorUserId,
            String authorDisplayName,
            OffsetDateTime createdAt,
            long sizeBytes,
            String sha256,
            String changeMessage,
            boolean current,
            boolean initialVersion) {

        public static VersionItem from(VersionRow row, boolean current) {
            String author = null;
            if (row.authorDisplayName() != null && !row.authorDisplayName().isBlank()) {
                author = row.authorDisplayName();
            } else if (row.authorEmail() != null && !row.authorEmail().isBlank()) {
                author = row.authorEmail();
            }
            OffsetDateTime timestamp = row.createdAt() == null
                    ? null
                    : row.createdAt().atOffset(ZoneOffset.UTC);
            return new VersionItem(row.id(), row.versionNumber(), row.authorUserId(), author,
                    timestamp, row.sizeBytes(), row.sha256(), row.changeMessage(),
                    current, row.versionNumber() == 1);
        }
    }
}
