package com.cloudstorage.service;

import com.cloudstorage.dto.FileComparisonResult;
import com.cloudstorage.dto.FileComparisonResult.VersionSummary;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.FileRecord;
import com.cloudstorage.model.FileVersionRecord;
import com.cloudstorage.repository.FileVersionRepository;
import com.cloudstorage.service.FileAccessService.FileOperation;
import com.cloudstorage.service.comparison.MyersLineDiff;
import com.cloudstorage.service.comparison.MyersLineDiff.DiffComputation;
import com.cloudstorage.service.comparison.TextVersionDecoder;
import com.cloudstorage.service.comparison.TextVersionDecoder.DecodedText;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class FileComparisonService {
    private static final Logger log = LoggerFactory.getLogger(FileComparisonService.class);

    private final FileAccessService fileAccess;
    private final FileVersionRepository versions;
    private final StorageService storage;
    private final TextVersionDecoder decoder;
    private final MyersLineDiff diffEngine;
    private final int defaultContextLines;
    private final int maxContextLines;
    private final long maxFileSizeBytes;
    private final Semaphore concurrencyLimit;

    @Autowired
    public FileComparisonService(FileAccessService fileAccess,
                                 FileVersionRepository versions,
                                 StorageService storage,
                                 @Value("${app.comparison.max-file-size-bytes:1048576}") long maxFileSizeBytes,
                                 @Value("${app.comparison.max-lines:20000}") int maxLines,
                                 @Value("${app.comparison.max-line-length:16384}") int maxLineLength,
                                 @Value("${app.comparison.max-edit-distance:2000}") int maxEditDistance,
                                 @Value("${app.comparison.max-diff-lines:10000}") int maxDiffLines,
                                 @Value("${app.comparison.default-context-lines:3}") int defaultContextLines,
                                 @Value("${app.comparison.max-context-lines:20}") int maxContextLines,
                                 @Value("${app.comparison.max-concurrent:8}") int maxConcurrent) {
        this.fileAccess = fileAccess;
        this.versions = versions;
        this.storage = storage;
        this.maxFileSizeBytes = maxFileSizeBytes;
        this.decoder = new TextVersionDecoder(maxFileSizeBytes, maxLines, maxLineLength);
        this.diffEngine = new MyersLineDiff(maxEditDistance, maxDiffLines);
        this.defaultContextLines = defaultContextLines;
        this.maxContextLines = maxContextLines;
        this.concurrencyLimit = new Semaphore(Math.max(1, maxConcurrent));
    }

    public FileComparisonResult compareVersions(UUID userId, UUID fileId,
                                                UUID baseVersionId, UUID targetVersionId) {
        return compareVersions(userId, fileId, baseVersionId, targetVersionId, null);
    }

    public FileComparisonResult compareVersions(UUID userId, UUID fileId,
                                                UUID baseVersionId, UUID targetVersionId,
                                                Integer requestedContextLines) {
        int context = resolveContextLines(requestedContextLines);
        FileRecord file = fileAccess.requireAccess(fileId, userId, FileOperation.READ_FILE);
        if (!decoder.isSupportedFileName(file.name())) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "comparison_unsupported_file");
        }
        FileVersionRecord baseVersion = versions.findReadyById(fileId, baseVersionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "file_version_not_found"));
        FileVersionRecord targetVersion = versions.findReadyById(fileId, targetVersionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "file_version_not_found"));

        if (baseVersion.sizeBytes() > maxFileSizeBytes || targetVersion.sizeBytes() > maxFileSizeBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "comparison_file_too_large");
        }

        if (!concurrencyLimit.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "comparison_busy");
        }
        try {
            DecodedText baseText = readAndDecode(file.name(), baseVersion);
            DecodedText targetText = baseVersion.id().equals(targetVersion.id())
                    ? baseText
                    : readAndDecode(file.name(), targetVersion);

            boolean lineEndingChanged = baseText.lineEnding() != targetText.lineEnding();
            boolean trailingNewlineChanged = baseText.trailingNewline() != targetText.trailingNewline();

            if (baseVersion.id().equals(targetVersion.id())
                    || (baseVersion.sha256() != null && baseVersion.sha256().equals(targetVersion.sha256()))) {
                return buildResult(file, baseVersion, targetVersion, context,
                        baseText, targetText, true, 0, 0, false, false, List.of());
            }

            DiffComputation diff = diffEngine.compute(baseText.lines(), targetText.lines(), context);
            boolean identical = diff.addedLines() == 0 && diff.removedLines() == 0
                    && !lineEndingChanged && !trailingNewlineChanged;
            return buildResult(file, baseVersion, targetVersion, context,
                    baseText, targetText, identical, diff.addedLines(), diff.removedLines(),
                    lineEndingChanged, trailingNewlineChanged, diff.hunks());
        } finally {
            concurrencyLimit.release();
        }
    }

    private DecodedText readAndDecode(String fileName, FileVersionRecord version) {
        try (InputStream input = storage.retrieve(version.storageKey())) {
            return decoder.decode(fileName, input);
        } catch (ApiException exception) {
            throw exception;
        } catch (IOException exception) {
            log.error("Could not read version {} of file {} for comparison", version.id(), version.fileId(), exception);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "comparison_failed");
        }
    }

    private int resolveContextLines(Integer requested) {
        if (requested == null) {
            return defaultContextLines;
        }
        if (requested < 0 || requested > maxContextLines) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "comparison_invalid_context");
        }
        return requested;
    }

    private static FileComparisonResult buildResult(FileRecord file,
                                                    FileVersionRecord baseVersion,
                                                    FileVersionRecord targetVersion,
                                                    int contextLines,
                                                    DecodedText baseText,
                                                    DecodedText targetText,
                                                    boolean identical,
                                                    int addedLines,
                                                    int removedLines,
                                                    boolean lineEndingChanged,
                                                    boolean trailingNewlineChanged,
                                                    List<FileComparisonResult.DiffHunk> hunks) {
        return new FileComparisonResult(
                file.id(),
                file.name(),
                toSummary(baseVersion),
                toSummary(targetVersion),
                identical ? "IDENTICAL" : "COMPARED",
                identical,
                addedLines,
                removedLines,
                contextLines,
                baseText.lineEnding().name(),
                targetText.lineEnding().name(),
                lineEndingChanged,
                baseText.trailingNewline(),
                targetText.trailingNewline(),
                trailingNewlineChanged,
                hunks);
    }

    private static VersionSummary toSummary(FileVersionRecord version) {
        return new VersionSummary(version.id(), version.versionNumber(), version.uploaderUserId(),
                version.createdAt(), version.sizeBytes(), version.sha256(), version.changeMessage());
    }
}
