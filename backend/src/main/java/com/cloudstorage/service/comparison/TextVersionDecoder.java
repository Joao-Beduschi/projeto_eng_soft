package com.cloudstorage.service.comparison;

import com.cloudstorage.exception.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;

public final class TextVersionDecoder {
    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "csv", "tsv", "json", "xml", "yaml", "yml",
            "html", "htm", "css", "js", "mjs", "cjs", "ts", "tsx", "jsx",
            "java", "kt", "kts", "py", "c", "cpp", "cc", "cxx", "h", "hpp",
            "cs", "go", "rs", "rb", "php", "sql", "sh", "bash", "zsh", "ps1", "bat",
            "properties", "ini", "toml", "conf", "cfg", "env", "gradle", "gitignore",
            "log", "svg");

    private static final Set<String> SUPPORTED_EXACT_NAMES = Set.of(
            "dockerfile", "makefile", "readme", "license", "procfile");

    private final long maxFileSizeBytes;
    private final int maxLines;
    private final int maxLineLength;

    public TextVersionDecoder(long maxFileSizeBytes, int maxLines, int maxLineLength) {
        this.maxFileSizeBytes = maxFileSizeBytes;
        this.maxLines = maxLines;
        this.maxLineLength = maxLineLength;
    }

    public boolean isSupportedFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return false;
        }
        String lower = fileName.strip().toLowerCase(Locale.ROOT);
        if (SUPPORTED_EXACT_NAMES.contains(lower)) {
            return true;
        }
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot == lower.length() - 1) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(lower.substring(dot + 1));
    }

    public DecodedText decode(String fileName, InputStream input) throws IOException {
        if (!isSupportedFileName(fileName)) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "comparison_unsupported_file");
        }
        byte[] bytes = readBounded(input);
        return decodeBytes(bytes);
    }

    public DecodedText decodeBytes(byte[] bytes) {
        if (bytes.length > maxFileSizeBytes) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "comparison_file_too_large");
        }
        if (containsBinaryControlBytes(bytes)) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "comparison_unsupported_file");
        }
        String text = decodeStrictUtf8(bytes);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        if (text.isEmpty()) {
            return new DecodedText(List.of(), LineEnding.NONE, false);
        }

        List<String> lines = new ArrayList<>();
        int lineStart = 0;
        int crlfCount = 0;
        int lfCount = 0;
        int crCount = 0;
        boolean trailingNewline = false;

        int length = text.length();
        for (int index = 0; index < length; index++) {
            char ch = text.charAt(index);
            if (ch == '\r' || ch == '\n') {
                String line = text.substring(lineStart, index);
                addLine(lines, line);
                if (ch == '\r') {
                    if (index + 1 < length && text.charAt(index + 1) == '\n') {
                        crlfCount++;
                        index++;
                    } else {
                        crCount++;
                    }
                } else {
                    lfCount++;
                }
                lineStart = index + 1;
                if (lineStart == length) {
                    trailingNewline = true;
                }
            }
        }
        if (lineStart < length) {
            addLine(lines, text.substring(lineStart));
        }

        LineEnding lineEnding = classifyLineEnding(lfCount, crlfCount, crCount);
        return new DecodedText(List.copyOf(lines), lineEnding, trailingNewline);
    }

    private byte[] readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxFileSizeBytes) {
                throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "comparison_file_too_large");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static boolean containsBinaryControlBytes(byte[] bytes) {
        for (byte value : bytes) {
            int unsigned = value & 0xFF;
            if (unsigned == 0x00) {
                return true;
            }
            if (unsigned < 0x20 && unsigned != '\t' && unsigned != '\n' && unsigned != '\r') {
                return true;
            }
        }
        return false;
    }

    private static String decodeStrictUtf8(byte[] bytes) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer chars = decoder.decode(ByteBuffer.wrap(bytes));
            return chars.toString();
        } catch (CharacterCodingException exception) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "comparison_invalid_encoding");
        }
    }

    private void addLine(List<String> lines, String line) {
        if (lines.size() >= maxLines) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "comparison_too_many_lines");
        }
        if (line.length() > maxLineLength) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "comparison_line_too_long");
        }
        lines.add(line);
    }

    private static LineEnding classifyLineEnding(int lfCount, int crlfCount, int crCount) {
        int kinds = (lfCount > 0 ? 1 : 0) + (crlfCount > 0 ? 1 : 0) + (crCount > 0 ? 1 : 0);
        if (kinds == 0) {
            return LineEnding.NONE;
        }
        if (kinds > 1) {
            return LineEnding.MIXED;
        }
        if (crlfCount > 0) {
            return LineEnding.CRLF;
        }
        if (lfCount > 0) {
            return LineEnding.LF;
        }
        return LineEnding.CR;
    }

    public enum LineEnding {
        NONE,
        LF,
        CRLF,
        CR,
        MIXED
    }

    public record DecodedText(List<String> lines, LineEnding lineEnding, boolean trailingNewline) {
    }
}
