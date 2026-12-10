package com.cloudstorage.dto;

import com.cloudstorage.dto.FileComparisonResult.DiffHunk;
import com.cloudstorage.dto.FileComparisonResult.DiffLine;
import com.cloudstorage.dto.VersionHistoryViewModel.VersionItem;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record FileComparisonPageView(UUID fileId, String fileName, List<VersionItem> versions) {
    public record SplitRow(DiffLine left, DiffLine right) {
        public Integer leftNumber() {
            return left == null ? null : left.oldLineNumber();
        }

        public Integer rightNumber() {
            return right == null ? null : right.newLineNumber();
        }
    }

    public record SplitHunk(DiffHunk hunk, List<SplitRow> rows) {
        public static SplitHunk from(DiffHunk hunk) {
            List<SplitRow> rows = new ArrayList<>();
            List<DiffLine> removed = new ArrayList<>();
            List<DiffLine> added = new ArrayList<>();
            for (DiffLine line : hunk.lines()) {
                switch (line.type()) {
                    case DELETION -> removed.add(line);
                    case ADDITION -> added.add(line);
                    case CONTEXT -> {
                        appendChangeRows(rows, removed, added);
                        rows.add(new SplitRow(line, line));
                    }
                }
            }
            appendChangeRows(rows, removed, added);
            return new SplitHunk(hunk, List.copyOf(rows));
        }

        // Pair by position within each uninterrupted change block for layout.
        private static void appendChangeRows(List<SplitRow> rows, List<DiffLine> removed, List<DiffLine> added) {
            int rowCount = Math.max(removed.size(), added.size());
            for (int index = 0; index < rowCount; index++) {
                DiffLine left = index < removed.size() ? removed.get(index) : null;
                DiffLine right = index < added.size() ? added.get(index) : null;
                rows.add(new SplitRow(left, right));
            }
            removed.clear();
            added.clear();
        }
    }
}
