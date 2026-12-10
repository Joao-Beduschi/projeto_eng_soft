package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.cloudstorage.dto.DiffLineType;
import com.cloudstorage.dto.FileComparisonPageView.SplitHunk;
import com.cloudstorage.dto.FileComparisonPageView.SplitRow;
import com.cloudstorage.dto.FileComparisonResult.DiffHunk;
import com.cloudstorage.dto.FileComparisonResult.DiffLine;
import java.util.List;
import org.junit.jupiter.api.Test;

class SplitDiffPresentationTest {
    @Test
    void alignsUnequalBlocksAndKeepsExactContentAndCoordinates() {
        var removedA = new DiffLine(DiffLineType.DELETION, 1, null, "  café");
        var removedB = new DiffLine(DiffLineType.DELETION, 2, null, "");
        var addedA = new DiffLine(DiffLineType.ADDITION, null, 1, "\t新");
        var context = new DiffLine(DiffLineType.CONTEXT, 3, 2, " ");
        var removedC = new DiffLine(DiffLineType.DELETION, 4, null, "last");
        var addedB = new DiffLine(DiffLineType.ADDITION, null, 3, "x".repeat(16000));
        var addedC = new DiffLine(DiffLineType.ADDITION, null, 4, "");
        var hunk = new DiffHunk(1, 4, 1, 4,
                List.of(removedA, removedB, addedA, context, removedC, addedB, addedC));

        var split = SplitHunk.from(hunk);
        assertSame(hunk, split.hunk());
        assertEquals(List.of(new SplitRow(removedA, addedA), new SplitRow(removedB, null),
                new SplitRow(context, context), new SplitRow(removedC, addedB), new SplitRow(null, addedC)),
                split.rows());
        assertEquals(3, split.rows().get(2).leftNumber());
        assertEquals(2, split.rows().get(2).rightNumber());
        assertNull(split.rows().getLast().leftNumber());
        assertNull(split.rows().get(1).rightNumber());
    }

    @Test
    void supportsEmptyAndOneSidedHunks() {
        var a = new DiffLine(DiffLineType.ADDITION, null, 1, "");
        var b = new DiffLine(DiffLineType.ADDITION, null, 2, "tail");
        assertEquals(List.of(), SplitHunk.from(new DiffHunk(0, 0, 0, 0, List.of())).rows());
        assertEquals(List.of(new SplitRow(null, a), new SplitRow(null, b)),
                SplitHunk.from(new DiffHunk(0, 0, 1, 2, List.of(a, b))).rows());
        var c = new DiffLine(DiffLineType.DELETION, 1, null, "");
        var d = new DiffLine(DiffLineType.DELETION, 2, null, "tail");
        assertEquals(List.of(new SplitRow(c, null), new SplitRow(d, null)),
                SplitHunk.from(new DiffHunk(1, 2, 0, 0, List.of(c, d))).rows());
    }
}
