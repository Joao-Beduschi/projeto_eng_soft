package com.cloudstorage.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record FileComparisonResult(
        UUID fileId,
        String fileName,
        VersionSummary baseVersion,
        VersionSummary targetVersion,
        String status,
        boolean identical,
        int addedLines,
        int removedLines,
        int contextLines,
        String baseLineEnding,
        String targetLineEnding,
        boolean lineEndingChanged,
        boolean baseTrailingNewline,
        boolean targetTrailingNewline,
        boolean trailingNewlineChanged,
        List<DiffHunk> hunks) {

    public record VersionSummary(
            UUID id,
            int versionNumber,
            UUID uploaderUserId,
            Instant createdAt,
            long sizeBytes,
            String sha256,
            String changeMessage) {
    }

    public record DiffHunk(
            int oldStart,
            int oldCount,
            int newStart,
            int newCount,
            List<DiffLine> lines) {
    }

    public record DiffLine(
            DiffLineType type,
            Integer oldLineNumber,
            Integer newLineNumber,
            String content) {
    }
}
