package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudstorage.dto.DiffLineType;
import com.cloudstorage.dto.FileComparisonResult.DiffHunk;
import com.cloudstorage.dto.FileComparisonResult.DiffLine;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.service.comparison.MyersLineDiff;
import com.cloudstorage.service.comparison.MyersLineDiff.DiffComputation;
import com.cloudstorage.service.comparison.TextVersionDecoder;
import com.cloudstorage.service.comparison.TextVersionDecoder.DecodedText;
import com.cloudstorage.service.comparison.TextVersionDecoder.LineEnding;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class FileComparisonEngineUnitTest {
    private final TextVersionDecoder decoder = new TextVersionDecoder(1024 * 1024, 20000, 16384);
    private final MyersLineDiff diff = new MyersLineDiff(2000, 10000);

    @Test
    void basicDiffCasesProduceAccurateCountsLineNumbersDirectionAndReconstruction() {
        // Identical
        DiffComputation identical = diff.compute(List.of("a", "b"), List.of("a", "b"), 3);
        assertEquals(0, identical.addedLines());
        assertEquals(0, identical.removedLines());
        assertTrue(identical.hunks().isEmpty());

        // Prompt example: base -> target
        List<String> v1 = List.of("Hello World", "This is the original document.", "The value is 10.");
        List<String> v2 = List.of("Hello World", "This is the updated document.", "The value is 20.", "A new line was added.");
        DiffComputation forward = diff.compute(v1, v2, 3);
        assertEquals(3, forward.addedLines());
        assertEquals(2, forward.removedLines());
        assertEquals(1, forward.hunks().size());
        DiffHunk hunk = forward.hunks().get(0);
        assertEquals(1, hunk.oldStart());
        assertEquals(3, hunk.oldCount());
        assertEquals(1, hunk.newStart());
        assertEquals(4, hunk.newCount());
        assertReconstructs(v1, v2, forward.fullOperations());

        // Reversed direction swaps additions and deletions
        DiffComputation reverse = diff.compute(v2, v1, 3);
        assertEquals(2, reverse.addedLines());
        assertEquals(3, reverse.removedLines());
        assertReconstructs(v2, v1, reverse.fullOperations());

        // Determinism
        assertEquals(forward.hunks(), diff.compute(v1, v2, 3).hunks());

        // One added line
        DiffComputation oneAdded = diff.compute(List.of("a", "c"), List.of("a", "b", "c"), 3);
        assertEquals(1, oneAdded.addedLines());
        assertEquals(0, oneAdded.removedLines());
        assertReconstructs(List.of("a", "c"), List.of("a", "b", "c"), oneAdded.fullOperations());

        // One removed line
        DiffComputation oneRemoved = diff.compute(List.of("a", "b", "c"), List.of("a", "c"), 3);
        assertEquals(0, oneRemoved.addedLines());
        assertEquals(1, oneRemoved.removedLines());
        assertReconstructs(List.of("a", "b", "c"), List.of("a", "c"), oneRemoved.fullOperations());

        // Completely different files
        List<String> d1 = List.of("one", "two", "three");
        List<String> d2 = List.of("four", "five");
        DiffComputation completelyDifferent = diff.compute(d1, d2, 3);
        assertEquals(2, completelyDifferent.addedLines());
        assertEquals(3, completelyDifferent.removedLines());
        assertReconstructs(d1, d2, completelyDifferent.fullOperations());

        // Empty base, empty target, both empty
        DiffComputation emptyToSome = diff.compute(List.of(), List.of("x", "y"), 3);
        assertEquals(2, emptyToSome.addedLines());
        assertEquals(0, emptyToSome.removedLines());
        assertEquals(0, emptyToSome.hunks().get(0).oldStart());
        assertEquals(1, emptyToSome.hunks().get(0).newStart());
        assertReconstructs(List.of(), List.of("x", "y"), emptyToSome.fullOperations());

        DiffComputation someToEmpty = diff.compute(List.of("x"), List.of(), 3);
        assertEquals(0, someToEmpty.addedLines());
        assertEquals(1, someToEmpty.removedLines());
        assertEquals(1, someToEmpty.hunks().get(0).oldStart());
        assertEquals(0, someToEmpty.hunks().get(0).newStart());
        assertReconstructs(List.of("x"), List.of(), someToEmpty.fullOperations());

        DiffComputation bothEmpty = diff.compute(List.of(), List.of(), 3);
        assertEquals(0, bothEmpty.addedLines());
        assertEquals(0, bothEmpty.removedLines());
        assertTrue(bothEmpty.hunks().isEmpty());
    }

    @Test
    void distantChangesProduceSeparateBoundedHunksAndPreserveWhitespaceAndRepeatedLines() {
        List<String> base = new ArrayList<>();
        List<String> target = new ArrayList<>();
        for (int i = 1; i <= 30; i++) {
            base.add("line-" + i);
            target.add("line-" + i);
        }
        target.set(1, "  line-2-leading-space"); // line 2 changed (whitespace significant)
        target.set(27, "line-28 ");              // line 28 trailing whitespace change

        DiffComputation computed = diff.compute(base, target, 3);
        assertEquals(2, computed.addedLines());
        assertEquals(2, computed.removedLines());
        assertEquals(2, computed.hunks().size());

        DiffHunk firstHunk = computed.hunks().get(0);
        assertEquals(1, firstHunk.oldStart());
        assertEquals(5, firstHunk.oldCount()); // lines 1..5 (context before=1, changed=2, context after=3..5)

        DiffHunk secondHunk = computed.hunks().get(1);
        assertEquals(25, secondHunk.oldStart());
        assertEquals(6, secondHunk.oldCount()); // lines 25..30

        // Repeated lines and blank lines
        List<String> repBase = List.of("", "dup", "dup", "", "end");
        List<String> repTarget = List.of("", "dup", "inserted", "dup", "", "end");
        DiffComputation repDiff = diff.compute(repBase, repTarget, 1);
        assertEquals(1, repDiff.addedLines());
        assertEquals(0, repDiff.removedLines());
        assertReconstructs(repBase, repTarget, repDiff.fullOperations());
    }

    @Test
    void decoderHandlesUnicodeBomLineEndingsTrailingNewlineAndRejectsBinaryOrInvalidUtf8() throws Exception {
        // UTF-8 BOM + Unicode + CRLF + trailing newline
        byte[] bomCrlf = ("\uFEFFOlá mundo 🚀\r\n日本語\r\n").getBytes(StandardCharsets.UTF_8);
        DecodedText decodedBom = decoder.decode("notes.md", new ByteArrayInputStream(bomCrlf));
        assertEquals(List.of("Olá mundo 🚀", "日本語"), decodedBom.lines());
        assertEquals(LineEnding.CRLF, decodedBom.lineEnding());
        assertTrue(decodedBom.trailingNewline());

        // LF without trailing newline
        byte[] lfNoTrail = "line1\nline2".getBytes(StandardCharsets.UTF_8);
        DecodedText decodedLf = decoder.decode("code.java", new ByteArrayInputStream(lfNoTrail));
        assertEquals(List.of("line1", "line2"), decodedLf.lines());
        assertEquals(LineEnding.LF, decodedLf.lineEnding());
        assertFalse(decodedLf.trailingNewline());

        // Binary file disguised as .txt (PNG signature + NUL bytes)
        byte[] disguisedPng = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x01};
        ApiException binaryErr = assertThrows(ApiException.class,
                () -> decoder.decode("fake.txt", new ByteArrayInputStream(disguisedPng)));
        assertEquals(415, binaryErr.status().value());
        assertEquals("comparison_unsupported_file", binaryErr.code());

        // Invalid UTF-8 bytes
        byte[] invalidUtf8 = new byte[] {(byte) 0xFF, (byte) 0xFE, 'a', 'b'};
        ApiException encodingErr = assertThrows(ApiException.class,
                () -> decoder.decode("bad.txt", new ByteArrayInputStream(invalidUtf8)));
        assertEquals(415, encodingErr.status().value());
        assertEquals("comparison_invalid_encoding", encodingErr.code());

        // Unsupported extension
        ApiException extErr = assertThrows(ApiException.class,
                () -> decoder.decode("archive.zip", new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8))));
        assertEquals(415, extErr.status().value());
        assertEquals("comparison_unsupported_file", extErr.code());
    }

    @Test
    void resourceLimitsAndPerformanceAreEnforcedSafely() {
        TextVersionDecoder tightDecoder = new TextVersionDecoder(32, 5, 10);
        assertEquals("comparison_file_too_large",
                assertThrows(ApiException.class, () -> tightDecoder.decodeBytes(new byte[33])).code());
        assertEquals("comparison_too_many_lines",
                assertThrows(ApiException.class, () -> tightDecoder.decodeBytes("1\n2\n3\n4\n5\n6".getBytes(StandardCharsets.UTF_8))).code());
        assertEquals("comparison_line_too_long",
                assertThrows(ApiException.class, () -> tightDecoder.decodeBytes("12345678901".getBytes(StandardCharsets.UTF_8))).code());

        // Complexity ceiling rejects pathological completely different inputs safely
        MyersLineDiff tightDiff = new MyersLineDiff(20, 50);
        List<String> a = new ArrayList<>();
        List<String> b = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            a.add("old-" + i);
            b.add("new-" + i);
        }
        assertEquals("comparison_too_complex",
                assertThrows(ApiException.class, () -> tightDiff.compute(a, b, 3)).code());

        // Output line limit
        MyersLineDiff tinyOut = new MyersLineDiff(100, 4);
        assertEquals("comparison_output_too_large",
                assertThrows(ApiException.class, () -> tinyOut.compute(
                        List.of("1", "2", "3", "4", "5"), List.of("a", "b", "c", "d", "e"), 3)).code());

        // Performance check: 10,000-line file with localized edits completes quickly
        List<String> largeBase = new ArrayList<>(10000);
        List<String> largeTarget = new ArrayList<>(10000);
        for (int i = 0; i < 10000; i++) {
            largeBase.add("record-" + i + "-value");
            largeTarget.add("record-" + i + "-value");
        }
        largeTarget.set(5000, "record-5000-updated");
        largeTarget.add(5001, "record-5000-extra");
        long startNanos = System.nanoTime();
        DiffComputation largeDiff = diff.compute(largeBase, largeTarget, 3);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertEquals(2, largeDiff.addedLines());
        assertEquals(1, largeDiff.removedLines());
        assertEquals(1, largeDiff.hunks().size());
        assertTrue(elapsedMs < 1000, "10k-line localized diff should complete well under 1s, took " + elapsedMs + "ms");
    }

    private static void assertReconstructs(List<String> expectedBase, List<String> expectedTarget, List<DiffLine> ops) {
        List<String> reconstructedBase = new ArrayList<>();
        List<String> reconstructedTarget = new ArrayList<>();
        int oldExpected = 1;
        int newExpected = 1;
        for (DiffLine line : ops) {
            switch (line.type()) {
                case CONTEXT -> {
                    assertEquals(oldExpected++, line.oldLineNumber());
                    assertEquals(newExpected++, line.newLineNumber());
                    reconstructedBase.add(line.content());
                    reconstructedTarget.add(line.content());
                }
                case DELETION -> {
                    assertEquals(oldExpected++, line.oldLineNumber());
                    assertNull(line.newLineNumber());
                    reconstructedBase.add(line.content());
                }
                case ADDITION -> {
                    assertNull(line.oldLineNumber());
                    assertEquals(newExpected++, line.newLineNumber());
                    reconstructedTarget.add(line.content());
                }
            }
        }
        assertEquals(expectedBase, reconstructedBase);
        assertEquals(expectedTarget, reconstructedTarget);
    }
}
