package com.cloudstorage.service.comparison;

import com.cloudstorage.dto.DiffLineType;
import com.cloudstorage.dto.FileComparisonResult.DiffHunk;
import com.cloudstorage.dto.FileComparisonResult.DiffLine;
import com.cloudstorage.exception.ApiException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;

public final class MyersLineDiff {
    private final int maxEditDistance;
    private final int maxDiffLines;

    public MyersLineDiff(int maxEditDistance, int maxDiffLines) {
        this.maxEditDistance = maxEditDistance;
        this.maxDiffLines = maxDiffLines;
    }

    public DiffComputation compute(List<String> baseLines, List<String> targetLines, int contextLines) {
        List<DiffLine> allOperations = computeFullOperations(baseLines, targetLines);
        int added = 0;
        int removed = 0;
        for (DiffLine op : allOperations) {
            if (op.type() == DiffLineType.ADDITION) {
                added++;
            } else if (op.type() == DiffLineType.DELETION) {
                removed++;
            }
        }
        List<DiffHunk> hunks = buildHunks(allOperations, contextLines);
        return new DiffComputation(added, removed, hunks, allOperations);
    }

    public List<DiffLine> computeFullOperations(List<String> baseLines, List<String> targetLines) {
        int baseSize = baseLines.size();
        int targetSize = targetLines.size();

        int prefix = 0;
        while (prefix < baseSize && prefix < targetSize
                && baseLines.get(prefix).equals(targetLines.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        while (suffix < (baseSize - prefix) && suffix < (targetSize - prefix)
                && baseLines.get(baseSize - 1 - suffix).equals(targetLines.get(targetSize - 1 - suffix))) {
            suffix++;
        }

        List<String> midBase = baseLines.subList(prefix, baseSize - suffix);
        List<String> midTarget = targetLines.subList(prefix, targetSize - suffix);

        List<DiffLine> result = new ArrayList<>(Math.max(baseSize, targetSize));
        for (int i = 0; i < prefix; i++) {
            result.add(new DiffLine(DiffLineType.CONTEXT, i + 1, i + 1, baseLines.get(i)));
        }

        if (!midBase.isEmpty() || !midTarget.isEmpty()) {
            result.addAll(myersMiddle(midBase, midTarget, prefix));
        }

        int baseSuffixStart = baseSize - suffix;
        int targetSuffixStart = targetSize - suffix;
        for (int i = 0; i < suffix; i++) {
            result.add(new DiffLine(DiffLineType.CONTEXT,
                    baseSuffixStart + i + 1,
                    targetSuffixStart + i + 1,
                    baseLines.get(baseSuffixStart + i)));
        }
        return List.copyOf(result);
    }

    private List<DiffLine> myersMiddle(List<String> a, List<String> b, int prefixOffset) {
        int n = a.size();
        int m = b.size();
        if (n == 0) {
            if (m > maxEditDistance) {
                throw tooComplex();
            }
            List<DiffLine> adds = new ArrayList<>(m);
            for (int j = 0; j < m; j++) {
                adds.add(new DiffLine(DiffLineType.ADDITION, null, prefixOffset + j + 1, b.get(j)));
            }
            return adds;
        }
        if (m == 0) {
            if (n > maxEditDistance) {
                throw tooComplex();
            }
            List<DiffLine> dels = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                dels.add(new DiffLine(DiffLineType.DELETION, prefixOffset + i + 1, null, a.get(i)));
            }
            return dels;
        }

        int maxD = Math.min(n + m, maxEditDistance);
        int offset = maxD;
        int[] v = new int[2 * maxD + 1];
        v[offset + 1] = 0;

        List<int[]> trace = new ArrayList<>();
        int foundD = -1;

        for (int d = 0; d <= maxD; d++) {
            for (int k = -d; k <= d; k += 2) {
                int x;
                if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                    x = v[offset + k + 1];
                } else {
                    x = v[offset + k - 1] + 1;
                }
                int y = x - k;
                while (x < n && y < m && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[offset + k] = x;
                if (x >= n && y >= m) {
                    foundD = d;
                    break;
                }
            }
            int[] snapshot = new int[2 * d + 1];
            System.arraycopy(v, offset - d, snapshot, 0, 2 * d + 1);
            trace.add(snapshot);
            if (foundD >= 0) {
                break;
            }
        }

        if (foundD < 0) {
            throw tooComplex();
        }

        List<DiffLine> reversed = new ArrayList<>(n + m);
        int x = n;
        int y = m;
        for (int d = foundD; d > 0; d--) {
            int[] prevV = trace.get(d - 1);
            int prevOffset = d - 1;
            int k = x - y;
            int prevK;
            if (k == -d || (k != d && prevV[(k - 1) + prevOffset] < prevV[(k + 1) + prevOffset])) {
                prevK = k + 1;
            } else {
                prevK = k - 1;
            }
            int prevX = prevV[prevK + prevOffset];
            int prevY = prevX - prevK;

            while (x > prevX && y > prevY) {
                reversed.add(new DiffLine(DiffLineType.CONTEXT, prefixOffset + x, prefixOffset + y, a.get(x - 1)));
                x--;
                y--;
            }

            if (x == prevX) {
                reversed.add(new DiffLine(DiffLineType.ADDITION, null, prefixOffset + prevY + 1, b.get(prevY)));
                y = prevY;
            } else {
                reversed.add(new DiffLine(DiffLineType.DELETION, prefixOffset + prevX + 1, null, a.get(prevX)));
                x = prevX;
            }
        }

        while (x > 0 && y > 0) {
            reversed.add(new DiffLine(DiffLineType.CONTEXT, prefixOffset + x, prefixOffset + y, a.get(x - 1)));
            x--;
            y--;
        }

        Collections.reverse(reversed);
        return reversed;
    }

    private List<DiffHunk> buildHunks(List<DiffLine> ops, int contextLines) {
        List<int[]> ranges = new ArrayList<>();
        int total = ops.size();
        for (int i = 0; i < total; i++) {
            if (ops.get(i).type() == DiffLineType.CONTEXT) {
                continue;
            }
            int start = Math.max(0, i - contextLines);
            int end = Math.min(total - 1, i + contextLines);
            if (!ranges.isEmpty() && start <= ranges.get(ranges.size() - 1)[1] + 1) {
                ranges.get(ranges.size() - 1)[1] = Math.max(ranges.get(ranges.size() - 1)[1], end);
            } else {
                ranges.add(new int[] {start, end});
            }
        }

        List<DiffHunk> hunks = new ArrayList<>(ranges.size());
        int emittedLines = 0;
        for (int[] range : ranges) {
            int start = range[0];
            int end = range[1];
            int length = end - start + 1;
            emittedLines += length;
            if (emittedLines > maxDiffLines) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "comparison_output_too_large");
            }

            List<DiffLine> hunkLines = ops.subList(start, end + 1);
            int oldCount = 0;
            int newCount = 0;
            Integer firstOld = null;
            Integer firstNew = null;
            for (DiffLine line : hunkLines) {
                if (line.oldLineNumber() != null) {
                    if (firstOld == null) {
                        firstOld = line.oldLineNumber();
                    }
                    oldCount++;
                }
                if (line.newLineNumber() != null) {
                    if (firstNew == null) {
                        firstNew = line.newLineNumber();
                    }
                    newCount++;
                }
            }
            int oldStart = firstOld != null ? firstOld : inferPrecedingOldLine(ops, start);
            int newStart = firstNew != null ? firstNew : inferPrecedingNewLine(ops, start);
            hunks.add(new DiffHunk(oldStart, oldCount, newStart, newCount, List.copyOf(hunkLines)));
        }
        return List.copyOf(hunks);
    }

    private static int inferPrecedingOldLine(List<DiffLine> ops, int index) {
        for (int i = index - 1; i >= 0; i--) {
            Integer line = ops.get(i).oldLineNumber();
            if (line != null) {
                return line;
            }
        }
        return 0;
    }

    private static int inferPrecedingNewLine(List<DiffLine> ops, int index) {
        for (int i = index - 1; i >= 0; i--) {
            Integer line = ops.get(i).newLineNumber();
            if (line != null) {
                return line;
            }
        }
        return 0;
    }

    private static ApiException tooComplex() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "comparison_too_complex");
    }

    public record DiffComputation(int addedLines, int removedLines, List<DiffHunk> hunks,
                                  List<DiffLine> fullOperations) {
    }
}
