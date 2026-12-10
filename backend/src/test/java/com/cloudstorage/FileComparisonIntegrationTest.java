package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudstorage.dto.FileComparisonResult;
import com.cloudstorage.dto.FileResponse;
import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.dto.FileVersionResponse;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.model.UserAccount;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileComparisonService;
import com.cloudstorage.service.FileService;
import com.cloudstorage.service.FileSharingService;
import com.cloudstorage.service.FileVersionService;
import com.cloudstorage.service.StorageService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class FileComparisonIntegrationTest {
    private static final String PASSWORD = "a sufficiently long comparison password";
    private static final Path STORAGE_ROOT = createTemporaryStorageRoot();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("cloud_storage_comparison_test")
            .withUsername("cloud_storage_test")
            .withPassword("integration-test-password");

    @Autowired private AuthService authService;
    @Autowired private FileService fileService;
    @Autowired private FileVersionService fileVersionService;
    @Autowired private FileSharingService fileSharingService;
    @Autowired private FileComparisonService fileComparisonService;
    @Autowired private StorageService storageService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Environment environment;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.storage.root", () -> STORAGE_ROOT.toString());
        registry.add("app.cors.allowed-origins", () -> "http://localhost:3000");
        registry.add("app.comparison.max-file-size-bytes", () -> "65536");
    }

    @BeforeEach
    void clearTestData() throws IOException {
        jdbc.update("UPDATE files SET status = 'deleting', current_version_id = NULL");
        jdbc.update("DELETE FROM file_shares");
        jdbc.update("DELETE FROM file_versions");
        jdbc.update("DELETE FROM files");
        jdbc.update("DELETE FROM folders");
        jdbc.update("DELETE FROM users");
        for (UUID key : storageService.listStoredKeys()) {
            storageService.delete(key);
        }
    }

    @Test
    void comparisonEndpointEnforcesAuthorizationReadOnlySemanticsAndStructuredDiffOutput() throws Exception {
        UserAccount alice = authService.register("cmp-owner@example.com", PASSWORD);
        UserAccount bob = authService.register("cmp-shared@example.com", PASSWORD);
        UserAccount carol = authService.register("cmp-unrelated@example.com", PASSWORD);

        byte[] v1Bytes = "Hello World\nThis is the original document.\nThe value is 10.\n".getBytes(StandardCharsets.UTF_8);
        byte[] v2Bytes = "Hello World\nThis is the updated document.\nThe value is 20.\nA new line was added.\n".getBytes(StandardCharsets.UTF_8);

        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "spec.txt", "text/plain", v1Bytes));
        FileResponse otherFile = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "other.txt", "text/plain", "other\n".getBytes(StandardCharsets.UTF_8)));

        UUID v1Id = fileVersionService.list(file.id(), alice.id()).versions().get(0).id();
        UUID otherV1Id = fileVersionService.list(otherFile.id(), alice.id()).versions().get(0).id();

        FileVersionResponse v2 = fileVersionService.upload(file.id(), alice.id(),
                FileVersionService.etag(file.id(), 1),
                new MockMultipartFile("file", "spec.txt", "text/plain", v2Bytes), "v2 changes");

        Set<UUID> storageKeysBefore = storageService.listStoredKeys();
        String v1ShaBefore = fileVersionService.get(file.id(), 1, alice.id()).sha256();
        String v2ShaBefore = fileVersionService.get(file.id(), 2, alice.id()).sha256();

        HttpClient clientA = loginApi(alice.email());
        HttpClient clientB = loginApi(bob.email());
        HttpClient clientC = loginApi(carol.email());

        String comparePath = "/api/files/" + file.id() + "/versions/compare?base=" + v1Id + "&target=" + v2.id();

        // Unauthenticated rejected with 401.
        assertEquals(401, get(HttpClient.newHttpClient(), comparePath).statusCode());

        // Owner A compares v1 -> v2.
        HttpResponse<String> ownerResp = get(clientA, comparePath);
        assertEquals(200, ownerResp.statusCode());
        assertEquals("private, no-store", ownerResp.headers().firstValue("Cache-Control").orElse(""));
        assertTrue(ownerResp.body().contains("\"identical\":false"));
        assertTrue(ownerResp.body().contains("\"addedLines\":3"));
        assertTrue(ownerResp.body().contains("\"removedLines\":2"));
        assertTrue(ownerResp.body().contains("\"type\":\"DELETION\""));
        assertTrue(ownerResp.body().contains("\"type\":\"ADDITION\""));
        assertFalse(ownerResp.body().contains("storageKey"));

        // Invalid context rejected with 400.
        assertEquals(400, get(clientA, comparePath + "&context=99").statusCode());
        assertEquals(400, get(clientA, comparePath + "&context=-1").statusCode());

        // Cross-file version ID manipulation rejected with 404.
        assertEquals(404, get(clientA,
                "/api/files/" + file.id() + "/versions/compare?base=" + v1Id + "&target=" + otherV1Id).statusCode());

        // B cannot compare before sharing; C cannot compare.
        assertEquals(404, get(clientB, comparePath).statusCode());
        assertEquals(404, get(clientC, comparePath).statusCode());

        // Share with B as VIEW -> B can compare.
        FileShareResponse share = fileSharingService.shareFile(file.id(), bob.email(), SharePermission.VIEW, alice.id());
        HttpResponse<String> viewResp = get(clientB, comparePath);
        assertEquals(200, viewResp.statusCode());
        assertTrue(viewResp.body().contains("\"addedLines\":3"));

        // Upgrade B to EDIT -> B creates v3 and compares v2 -> v3.
        fileSharingService.updateSharePermission(file.id(), share.id(), SharePermission.EDIT, alice.id());
        byte[] v3Bytes = "Hello World\r\nThis is the updated document.\r\nThe value is 20.\r\nA new line was added.\r\n"
                .getBytes(StandardCharsets.UTF_8);
        FileVersionResponse v3 = fileVersionService.upload(file.id(), bob.id(),
                FileVersionService.etag(file.id(), 2),
                new MockMultipartFile("file", "spec.txt", "text/plain", v3Bytes), "CRLF conversion");
        FileComparisonResult lineEndingOnly = fileComparisonService.compareVersions(bob.id(), file.id(), v2.id(), v3.id());
        assertFalse(lineEndingOnly.identical());
        assertEquals(0, lineEndingOnly.addedLines());
        assertEquals(0, lineEndingOnly.removedLines());
        assertTrue(lineEndingOnly.lineEndingChanged());
        assertEquals("LF", lineEndingOnly.baseLineEnding());
        assertEquals("CRLF", lineEndingOnly.targetLineEnding());

        // Revoke B's access -> B can no longer compare.
        fileSharingService.revokeShare(file.id(), share.id(), alice.id());
        assertEquals(404, get(clientB, comparePath).statusCode());
        assertEquals(404, get(clientC, comparePath).statusCode());

        // Verify comparison remained 100% read-only.
        assertEquals(3, fileVersionService.list(file.id(), alice.id()).currentVersionNumber());
        assertEquals(v1ShaBefore, fileVersionService.get(file.id(), 1, alice.id()).sha256());
        assertEquals(v2ShaBefore, fileVersionService.get(file.id(), 2, alice.id()).sha256());
        assertEquals(storageKeysBefore.size() + 1, storageService.listStoredKeys().size());
        assertEquals(alice.id(), jdbc.queryForObject("SELECT owner_id FROM files WHERE id = ?", UUID.class, file.id()));
    }

    @Test
    void unsupportedBinaryInvalidUtf8AndOversizedFilesFailSafelyWhileStayingDownloadable() throws Exception {
        UserAccount alice = authService.register("cmp-limits@example.com", PASSWORD);
        HttpClient clientA = loginApi(alice.email());

        // Unsupported binary extension (.png)
        byte[] pngBytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a};
        FileResponse png = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "image.png", "image/png", pngBytes));
        UUID pngV1 = fileVersionService.list(png.id(), alice.id()).versions().get(0).id();
        HttpResponse<String> pngCmp = get(clientA,
                "/api/files/" + png.id() + "/versions/compare?base=" + pngV1 + "&target=" + pngV1);
        assertEquals(415, pngCmp.statusCode());
        assertTrue(pngCmp.body().contains("\"code\":\"comparison_unsupported_file\""));

        // Binary disguised as .txt
        FileResponse disguised = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "disguised.txt", "text/plain", new byte[] {'a', 0x00, 'b'}));
        UUID disguisedV1 = fileVersionService.list(disguised.id(), alice.id()).versions().get(0).id();
        HttpResponse<String> disguisedCmp = get(clientA,
                "/api/files/" + disguised.id() + "/versions/compare?base=" + disguisedV1 + "&target=" + disguisedV1);
        assertEquals(415, disguisedCmp.statusCode());
        assertTrue(disguisedCmp.body().contains("\"code\":\"comparison_unsupported_file\""));

        // Oversized text file (> 64 KiB configured in test) rejected for comparison (413) but remains downloadable!
        byte[] largeText = ("line-of-text\n".repeat(6000)).getBytes(StandardCharsets.UTF_8); // ~78 KiB
        FileResponse large = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "large.txt", "text/plain", largeText));
        UUID largeV1 = fileVersionService.list(large.id(), alice.id()).versions().get(0).id();
        HttpResponse<String> largeCmp = get(clientA,
                "/api/files/" + large.id() + "/versions/compare?base=" + largeV1 + "&target=" + largeV1);
        assertEquals(413, largeCmp.statusCode());
        assertTrue(largeCmp.body().contains("\"code\":\"comparison_file_too_large\""));

        // Original oversized file is still downloadable byte-for-byte.
        FileService.DownloadFile dl = fileService.openDownload(large.id(), alice.id());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        fileService.writeDownload(dl, out);
        assertArrayEquals(largeText, out.toByteArray());
    }

    @Test
    void mvcComparisonRendersEscapedDirectionalDiffAndHonorsSharingWithoutWrites() throws Exception {
        UserAccount owner = authService.register("mvc-owner@example.test", PASSWORD);
        UserAccount viewer = authService.register("mvc-viewer@example.test", PASSWORD);
        UserAccount editor = authService.register("mvc-editor@example.test", PASSWORD);
        UserAccount stranger = authService.register("mvc-stranger@example.test", PASSWORD);
        HttpClient ownerClient = loginApi(owner.email());
        HttpClient viewClient = loginApi(viewer.email());
        HttpClient editClient = loginApi(editor.email());
        HttpClient strangerClient = loginApi(stranger.email());
        String original = "context\nremoved\n";
        String modified = "context\n  <script>alert(1)</script>\n\t<img src=x onerror=alert(1)>\n<div onclick=alert(1)>ação</div>\n";
        FileResponse file = fileService.upload(owner.id(), null, text("draft.txt", original));
        UUID first = fileVersionService.get(file.id(), 1, owner.id()).id();
        String route = "/files/" + file.id() + "/versions/compare";
        HttpResponse<String> selection = get(ownerClient, route);
        assertEquals(200, selection.statusCode(), selection.body());
        assertTrue(selection.body().contains("name=\"base\""));
        assertEquals(200, get(ownerClient, comparisonUrl(route, first, first)).statusCode());

        FileVersionResponse second = fileVersionService.upload(file.id(), owner.id(),
                FileVersionService.etag(file.id(), 1), text("draft.txt", modified), null);
        FileVersionResponse third = fileVersionService.upload(file.id(), owner.id(),
                FileVersionService.etag(file.id(), 2), text("draft.txt", original), null);
        FileResponse other = fileService.upload(owner.id(), null, text("other.txt", "private marker"));
        UUID otherId = fileVersionService.get(other.id(), 1, owner.id()).id();
        FileShareResponse grant = fileSharingService.shareFile(file.id(), viewer.email(), SharePermission.VIEW, owner.id());
        fileSharingService.shareFile(file.id(), editor.email(), SharePermission.EDIT, owner.id());

        var historyBefore = fileVersionService.list(file.id(), owner.id());
        var keysBefore = storageService.listStoredKeys();
        var sharesBefore = fileSharingService.listFileShares(file.id(), owner.id());
        String path = comparisonUrl(route, first, second.id()) + "&lang=en";
        HttpResponse<String> unified = get(ownerClient, path);
        assertEquals(200, unified.statusCode(), unified.body());
        assertEquals("private, no-store", unified.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(unified.body().contains("diff-unified"));
        assertTrue(unified.body().contains("Version 1 → Version 2"));
        assertTrue(unified.body().contains("+3 added lines"));
        assertTrue(unified.body().contains("−1 removed lines"));
        assertTrue(unified.body().contains(">context</td>"));
        assertTrue(unified.body().contains(">removed</td>"));
        assertTrue(unified.body().contains(">4</td>"));
        assertTrue(unified.body().contains("  &lt;script&gt;alert(1)&lt;/script&gt;"));
        assertTrue(unified.body().contains("\t&lt;img"));
        assertTrue(unified.body().contains("&lt;div onclick=alert(1)&gt;ação"));
        assertFalse(unified.body().contains("<img src=x"));
        assertFalse(unified.body().contains("<script>"));

        for (HttpClient client : java.util.List.of(viewClient, editClient)) {
            HttpResponse<String> split = get(client, path + "&view=split");
            assertEquals(200, split.statusCode(), split.body());
            assertTrue(split.body().contains("diff-split"));
            assertTrue(split.body().contains("diff-placeholder"));
            assertTrue(split.body().contains(">removed</td>"));
            assertTrue(split.body().contains("&lt;script&gt;"));
        }
        HttpResponse<String> reversed = get(ownerClient, comparisonUrl(route, second.id(), first) + "&lang=en&view=split");
        assertEquals(200, reversed.statusCode(), reversed.body());
        assertTrue(reversed.body().contains("+1 added lines"));
        assertTrue(reversed.body().contains("−3 removed lines"));
        assertTrue(get(ownerClient, comparisonUrl(route, first, third.id()) + "&lang=en").body()
                .contains("No differences found"));
        HttpResponse<String> portuguese = get(ownerClient, comparisonUrl(route, first, second.id()) + "&lang=pt-BR&view=split");
        assertEquals(200, portuguese.statusCode());
        assertTrue(portuguese.body().contains("Versão base"));
        assertTrue(portuguese.body().contains("Lado a lado"));

        assertEquals(400, get(ownerClient, route + "?base=" + first).statusCode());
        assertEquals(400, get(ownerClient, route + "?base=invalid&target=" + first).statusCode());
        assertEquals(400, get(ownerClient, path + "&view=invalid").statusCode());
        assertEquals(404, get(ownerClient, comparisonUrl(route, first, otherId)).statusCode());
        HttpResponse<String> denied = get(strangerClient, path);
        assertEquals(404, denied.statusCode());
        assertFalse(denied.body().contains("draft.txt"));
        assertEquals(401, get(HttpClient.newHttpClient(), route).statusCode());

        assertEquals(historyBefore, fileVersionService.list(file.id(), owner.id()));
        assertEquals(keysBefore, storageService.listStoredKeys());
        assertEquals(sharesBefore, fileSharingService.listFileShares(file.id(), owner.id()));
        assertEquals(owner.id(), jdbc.queryForObject("SELECT owner_id FROM files WHERE id = ?", UUID.class, file.id()));
        for (var version : historyBefore.versions()) {
            String download = "/files/" + file.id() + "/versions/" + version.id() + "/download";
            var bytes = get(ownerClient, download);
            assertEquals(200, bytes.statusCode());
            assertEquals(version.versionNumber() == 2 ? modified : original, bytes.body());
        }
        fileSharingService.revokeShare(file.id(), grant.id(), owner.id());
        assertEquals(404, get(viewClient, path).statusCode());
        assertEquals(200, get(editClient, path).statusCode());
    }

    @Test
    void mvcComparisonPreservesEngineErrorStatusesAndAuthorizedDownloads() throws Exception {
        UserAccount owner = authService.register("mvc-limits@example.test", PASSWORD);
        HttpClient client = loginApi(owner.email());
        for (String filename : java.util.List.of("binary.pdf", "binary.txt", "oversized.txt")) {
            byte[] content = filename.startsWith("oversized") ? new byte[65537] : new byte[] {0};
            FileResponse file = fileService.upload(owner.id(), null,
                    new MockMultipartFile("file", filename, "application/octet-stream", content));
            UUID id = fileVersionService.get(file.id(), 1, owner.id()).id();
            String route = "/files/" + file.id() + "/versions";
            HttpResponse<String> result = get(client, comparisonUrl(route + "/compare", id, id) + "&lang=en");
            assertEquals(filename.startsWith("oversized") ? 413 : 415, result.statusCode(), result.body());
            assertTrue(result.body().contains("role=\"alert\""));
            assertTrue(result.body().contains(route + "/" + id + "/download"));
        }
    }

    private static MockMultipartFile text(String name, String content) {
        return new MockMultipartFile("file", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
    }

    private static String comparisonUrl(String route, UUID base, UUID target) {
        return route + "?base=" + base + "&target=" + target;
    }

    @Test
    void task14ComparisonDistinguishesReorderedMixedLineEndings() {
        var owner = authService.register("task14-newlines@example.test", PASSWORD);
        var file = fileService.upload(owner.id(), null, text("mixed.txt", "alpha\r\nbeta\ngamma\n"));
        var base = fileVersionService.get(file.id(), 1, owner.id());
        var target = fileVersionService.upload(file.id(), owner.id(), FileVersionService.etag(file.id(), 1),
                text("mixed.txt", "alpha\nbeta\r\ngamma\n"), null);
        assertFalse(base.sha256().equals(target.sha256()));
        var diff = fileComparisonService.compareVersions(owner.id(), file.id(), base.id(), target.id());
        assertEquals(0, diff.addedLines());
        assertEquals(0, diff.removedLines());
        assertFalse(diff.identical(), "Moving a CRLF terminator to a different line changes content");
    }

    @Test
    void task14ParallelReadComparisonsKeepResultsDirectionalAndHistoryStable() throws Exception {
        var owner = authService.register("task14-compare-owner@example.test", PASSWORD);
        var reader = authService.register("task14-compare-reader@example.test", PASSWORD);
        var file = fileService.upload(owner.id(), null, text("parallel.txt", "alpha\nold\nend\n"));
        var first = fileVersionService.get(file.id(), 1, owner.id());
        var second = fileVersionService.upload(file.id(), owner.id(), FileVersionService.etag(file.id(), 1),
                text("parallel.txt", "alpha\nnew\nanother\nend\n"), null);
        fileSharingService.shareFile(file.id(), reader.email(), SharePermission.VIEW, owner.id());
        var before = storageService.listStoredKeys();
        var history = fileVersionService.list(file.id(), owner.id());
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 5; round++) {
                var start = new java.util.concurrent.CountDownLatch(1);
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<FileComparisonResult>>();
                for (int i = 0; i < 4; i++) {
                    boolean forward = i % 2 == 0;
                    tasks.add(workers.submit(() -> {
                        start.await();
                        return fileComparisonService.compareVersions(forward ? owner.id() : reader.id(), file.id(),
                                forward ? first.id() : second.id(), forward ? second.id() : first.id());
                    }));
                }
                start.countDown();
                for (int i = 0; i < tasks.size(); i++) {
                    var diff = tasks.get(i).get(10, java.util.concurrent.TimeUnit.SECONDS);
                    assertEquals(i % 2 == 0 ? 2 : 1, diff.addedLines());
                    assertEquals(i % 2 == 0 ? 1 : 2, diff.removedLines());
                    assertEquals(file.id(), diff.fileId());
                }
            }
        }
        assertEquals(before, storageService.listStoredKeys());
        assertEquals(history, fileVersionService.list(file.id(), owner.id()));
    }

    private HttpClient loginApi(String email) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String csrf = extractToken(get(client, "/api/auth/csrf").body());
        HttpResponse<String> login = client.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/api/auth/login"))
                .header("X-CSRF-TOKEN", csrf)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode());
        return client;
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String extractToken(String json) {
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(json);
        assertTrue(m.find());
        return m.group(1);
    }

    private String baseUrl() {
        return "http://localhost:" + environment.getProperty("local.server.port", Integer.class);
    }

    private static Path createTemporaryStorageRoot() {
        try {
            return Files.createTempDirectory("cloud-storage-comparison-");
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
