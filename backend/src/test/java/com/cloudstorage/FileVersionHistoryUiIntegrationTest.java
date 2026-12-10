package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudstorage.dto.FileResponse;
import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.dto.FileVersionHistoryResponse;
import com.cloudstorage.dto.ProfileRequests.UpdateProfileRequest;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.model.UserAccount;
import com.cloudstorage.repository.UserRepository;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileService;
import com.cloudstorage.service.FileSharingService;
import com.cloudstorage.service.FileVersionService;
import com.cloudstorage.service.StorageService;
import com.cloudstorage.service.UserProfileService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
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
class FileVersionHistoryUiIntegrationTest {
    private static final String PASSWORD = "a sufficiently long version ui password";
    private static final Path STORAGE_ROOT = createTemporaryStorageRoot();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("cloud_storage_version_ui_test")
            .withUsername("cloud_storage_test")
            .withPassword("integration-test-password");

    @Autowired private AuthService authService;
    @Autowired private FileService fileService;
    @Autowired private FileVersionService fileVersionService;
    @Autowired private FileSharingService fileSharingService;
    @Autowired private UserProfileService userProfileService;
    @Autowired private UserRepository userRepository;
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
    void versionHistoryUiSupportsThreeAccountPermissionsUploadRestoreDownloadAndRevocation() throws Exception {
        UserAccount alice = register("ui-owner-a@example.com");
        UserAccount bob = register("ui-collab-b@example.com");
        UserAccount carol = register("ui-unrelated-c@example.com");
        userProfileService.updateDisplayName(principal(alice), new UpdateProfileRequest("Alice Author"));
        userProfileService.updateDisplayName(principal(bob), new UpdateProfileRequest("Bob Editor"));

        byte[] v1Bytes = "version-one-original-payload".getBytes(StandardCharsets.UTF_8);
        byte[] v2Bytes = "version-two-owner-upload".getBytes(StandardCharsets.UTF_8);
        byte[] v3Bytes = "version-three-bob-edit".getBytes(StandardCharsets.UTF_8);

        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "report.txt", "text/plain", v1Bytes));
        FileResponse otherFile = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "other.txt", "text/plain", "other".getBytes(StandardCharsets.UTF_8)));

        HttpClient clientA = loginBrowser(alice.email());
        HttpClient clientB = loginBrowser(bob.email());
        HttpClient clientC = loginBrowser(carol.email());

        // Workspace links directly to version history.
        HttpResponse<String> workspace = get(clientA, "/files");
        assertEquals(200, workspace.statusCode());
        assertTrue(workspace.body().contains("/files/" + file.id() + "/versions"));

        // Owner A opens version history page (default pt-BR).
        HttpResponse<String> aPage1 = get(clientA, "/files/" + file.id() + "/versions");
        assertEquals(200, aPage1.statusCode());
        assertTrue(aPage1.body().contains("report.txt"));
        assertTrue(aPage1.body().contains("Versão 1 — Atual"));
        assertTrue(aPage1.body().contains("Alice Author"));
        assertTrue(aPage1.body().contains("id=\"upload-version-form\""));

        // CSRF rejection on upload form.
        String etag1 = extractInputValue(aPage1.body(), "expectedEtag");
        HttpResponse<String> missingCsrf = postMultipartVersion(clientA, "/files/" + file.id() + "/versions",
                null, etag1, v2Bytes, "no csrf");
        assertEquals(403, missingCsrf.statusCode());

        // Owner A uploads v2 through the MVC form.
        String csrfA = extractCsrf(aPage1.body());
        HttpResponse<String> uploadV2 = postMultipartVersion(clientA, "/files/" + file.id() + "/versions",
                csrfA, etag1, v2Bytes, "Updated by Alice");
        assertEquals(302, uploadV2.statusCode());
        assertTrue(uploadV2.headers().firstValue("Location").orElseThrow().endsWith("/files/" + file.id() + "/versions"));

        HttpResponse<String> aPage2 = get(clientA, "/files/" + file.id() + "/versions");
        assertEquals(200, aPage2.statusCode());
        assertTrue(aPage2.body().contains("Versão 2 — Atual"));
        assertTrue(aPage2.body().contains("Updated by Alice"));
        // Newest-first ordering: version 2 appears before version 1 in HTML.
        assertTrue(aPage2.body().indexOf("data-version-number=\"2\"")
                < aPage2.body().indexOf("data-version-number=\"1\""));

        // Owner A downloads Version 1 and verifies exact original SHA-256.
        FileVersionHistoryResponse apiHistory = fileVersionService.list(file.id(), alice.id());
        UUID v1Id = apiHistory.versions().get(0).id();
        UUID otherFileV1Id = fileVersionService.list(otherFile.id(), alice.id()).versions().get(0).id();
        HttpResponse<byte[]> v1DownloadA = getBytes(clientA, "/files/" + file.id() + "/versions/" + v1Id + "/download");
        assertEquals(200, v1DownloadA.statusCode());
        assertArrayEquals(v1Bytes, v1DownloadA.body());
        assertEquals(sha256(v1Bytes), sha256(v1DownloadA.body()));

        // Manipulated versionId from another file returns 404.
        assertEquals(404, getBytes(clientA, "/files/" + file.id() + "/versions/" + otherFileV1Id + "/download").statusCode());

        // Share with B as VIEW: B can open history & download, cannot see or invoke upload/restore.
        FileShareResponse share = fileSharingService.shareFile(file.id(), bob.email(), SharePermission.VIEW, alice.id());
        HttpResponse<String> bViewPage = get(clientB, "/files/" + file.id() + "/versions?lang=en");
        assertEquals(200, bViewPage.statusCode());
        assertTrue(bViewPage.body().contains("Version history"));
        assertTrue(bViewPage.body().contains("Read-only"));
        assertTrue(bViewPage.body().contains("Alice Author"));
        assertFalse(bViewPage.body().contains("id=\"upload-version-form\""));
        assertFalse(bViewPage.body().contains("version-restore-form"));

        HttpResponse<byte[]> bV1Download = getBytes(clientB, "/files/" + file.id() + "/versions/" + v1Id + "/download");
        assertEquals(200, bV1Download.statusCode());
        assertEquals(sha256(v1Bytes), sha256(bV1Download.body()));

        String csrfB = extractCsrf(bViewPage.body());
        assertEquals(403, postMultipartVersion(clientB, "/files/" + file.id() + "/versions",
                csrfB, FileVersionService.etag(file.id(), 2), v3Bytes, "unauthorized").statusCode());
        assertEquals(403, postForm(clientB, "/files/" + file.id() + "/versions/" + v1Id + "/restore",
                "_csrf=" + encoded(csrfB) + "&expectedEtag=" + encoded(FileVersionService.etag(file.id(), 2))).statusCode());

        // Upgrade B to EDIT: B uploads v3 and restores v1 as v4, both attributed to Bob Editor.
        fileSharingService.updateSharePermission(file.id(), share.id(), SharePermission.EDIT, alice.id());
        HttpResponse<String> bEditPage = get(clientB, "/files/" + file.id() + "/versions");
        assertEquals(200, bEditPage.statusCode());
        assertTrue(bEditPage.body().contains("Editor"));
        assertTrue(bEditPage.body().contains("id=\"upload-version-form\""));
        assertTrue(bEditPage.body().contains("version-restore-form"));

        HttpResponse<String> bUploadV3 = postMultipartVersion(clientB, "/files/" + file.id() + "/versions",
                extractCsrf(bEditPage.body()), extractInputValue(bEditPage.body(), "expectedEtag"),
                v3Bytes, "Bob collaborative edit");
        assertEquals(302, bUploadV3.statusCode());

        HttpResponse<String> bAfterV3 = get(clientB, "/files/" + file.id() + "/versions");
        assertEquals(200, bAfterV3.statusCode());
        assertTrue(bAfterV3.body().contains("Version 3 — Current"));
        assertTrue(bAfterV3.body().contains("Bob Editor"));
        assertTrue(bAfterV3.body().contains("Bob collaborative edit"));

        // Stale ETag submission on restore shows 412 conflict without overwriting v3.
        HttpResponse<String> staleRestore = postForm(clientB, "/files/" + file.id() + "/versions/" + v1Id + "/restore",
                "_csrf=" + encoded(extractCsrf(bAfterV3.body()))
                        + "&expectedEtag=" + encoded(FileVersionService.etag(file.id(), 1)));
        assertEquals(412, staleRestore.statusCode());
        assertTrue(staleRestore.body().contains("Version 3 — Current"));

        // Valid restore of Version 1 by B creates Version 4 attributed to B with exact v1 bytes.
        HttpResponse<String> bRestoreV1 = postForm(clientB, "/files/" + file.id() + "/versions/" + v1Id + "/restore",
                "_csrf=" + encoded(extractCsrf(bAfterV3.body()))
                        + "&expectedEtag=" + encoded(extractInputValue(bAfterV3.body(), "expectedEtag")));
        assertEquals(302, bRestoreV1.statusCode());

        HttpResponse<String> bAfterV4 = get(clientB, "/files/" + file.id() + "/versions");
        assertEquals(200, bAfterV4.statusCode());
        assertTrue(bAfterV4.body().contains("Version 4 — Current"));
        assertEquals(bob.id(), fileVersionService.get(file.id(), 4, alice.id()).uploaderUserId());
        HttpResponse<byte[]> currentDownload = getBytes(clientB, "/api/files/" + file.id() + "/download");
        assertEquals(200, currentDownload.statusCode());
        assertEquals(sha256(v1Bytes), sha256(currentDownload.body()));

        // Unrelated User C cannot open version history or download.
        assertEquals(404, get(clientC, "/files/" + file.id() + "/versions").statusCode());
        assertEquals(404, getBytes(clientC, "/files/" + file.id() + "/versions/" + v1Id + "/download").statusCode());

        // Owner A revokes B's access -> B's subsequent requests fail safely with 404.
        fileSharingService.revokeShare(file.id(), share.id(), alice.id());
        assertEquals(404, get(clientB, "/files/" + file.id() + "/versions").statusCode());
        assertEquals(404, getBytes(clientB, "/files/" + file.id() + "/versions/" + v1Id + "/download").statusCode());
        assertEquals(404, postMultipartVersion(clientB, "/files/" + file.id() + "/versions",
                extractCsrf(bAfterV4.body()), FileVersionService.etag(file.id(), 4), v3Bytes, "after revoke").statusCode());
    }

    @Test
    void versionHistoryUiEscapesUntrustedTextSupportsPaginationAndSwitchesLocale() throws Exception {
        UserAccount alice = register("ui-pagination@example.com");
        userProfileService.updateDisplayName(principal(alice), new UpdateProfileRequest("<img src=x onerror=alert(1)>"));

        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "<img onerror=alert(2)>.txt", "text/plain",
                        "v1".getBytes(StandardCharsets.UTF_8)));
        for (int version = 2; version <= 23; version++) {
            fileVersionService.upload(file.id(), alice.id(), FileVersionService.etag(file.id(), version - 1),
                    new MockMultipartFile("file", "x.txt", "text/plain", ("v" + version).getBytes(StandardCharsets.UTF_8)),
                    "note-" + version);
        }

        HttpClient clientA = loginBrowser(alice.email());
        HttpResponse<String> page1 = get(clientA, "/files/" + file.id() + "/versions?lang=en");
        assertEquals(200, page1.statusCode());
        // Safe HTML escaping for filename and author name.
        assertTrue(page1.body().contains("&lt;img onerror=alert(2)&gt;.txt"));
        assertFalse(page1.body().contains("<img onerror=alert(2)>"));
        assertTrue(page1.body().contains("&lt;img src=x onerror=alert(1)&gt;"));
        assertFalse(page1.body().contains("<img src=x onerror=alert(1)>"));

        // Page 1 shows versions 23..4 and pagination link to page 2.
        assertTrue(page1.body().contains("Page 1 of 2"));
        assertTrue(page1.body().contains("data-version-number=\"23\""));
        assertTrue(page1.body().contains("data-version-number=\"4\""));
        assertFalse(page1.body().contains("data-version-number=\"3\""));

        // Page 2 in Portuguese shows versions 3..1.
        HttpResponse<String> page2 = get(clientA, "/files/" + file.id() + "/versions?page=2&lang=pt-BR");
        assertEquals(200, page2.statusCode());
        assertTrue(page2.body().contains("Página 2 de 2"));
        assertTrue(page2.body().contains("data-version-number=\"3\""));
        assertTrue(page2.body().contains("data-version-number=\"1\""));
        assertFalse(page2.body().contains("data-version-number=\"23\""));
    }

    private UserAccount register(String email) {
        return authService.register(email, PASSWORD);
    }

    private UserPrincipal principal(UserAccount account) {
        return new UserPrincipal(account.id(), account.email(), account.passwordHash(),
                userRepository.findCredentialVersion(account.id()).orElse(0L));
    }

    private HttpClient loginBrowser(String email) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpResponse<String> loginPage = get(client, "/login");
        String csrf = extractCsrf(loginPage.body());
        HttpResponse<String> login = postForm(client, "/login",
                "email=" + encoded(email) + "&password=" + encoded(PASSWORD) + "&_csrf=" + encoded(csrf));
        assertEquals(302, login.statusCode());
        return client;
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Accept", "text/html").GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(HttpClient client, String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Accept", "text/html")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postMultipartVersion(HttpClient client, String path, String csrf,
                                                      String expectedEtag, byte[] content, String message)
            throws Exception {
        String boundary = "MvcVersionBoundary" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (csrf != null) {
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"_csrf\"\r\n\r\n"
                    + csrf + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        if (expectedEtag != null) {
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"expectedEtag\"\r\n\r\n"
                    + expectedEtag + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        if (message != null) {
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"changeMessage\"\r\n\r\n"
                    + message + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"upload.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(content);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Accept", "text/html")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String extractCsrf(String html) {
        return extractInputValue(html, "_csrf");
    }

    private static String extractInputValue(String html, String name) {
        Matcher m1 = Pattern.compile("name=\"" + Pattern.quote(name) + "\"[^>]*value=\"([^\"]+)\"").matcher(html);
        if (m1.find()) {
            return m1.group(1).replace("&quot;", "\"");
        }
        Matcher m2 = Pattern.compile("value=\"([^\"]+)\"[^>]*name=\"" + Pattern.quote(name) + "\"").matcher(html);
        assertTrue(m2.find(), "Expected hidden input " + name + " in HTML");
        return m2.group(1).replace("&quot;", "\"");
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String baseUrl() {
        return "http://localhost:" + environment.getProperty("local.server.port", Integer.class);
    }

    private String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Path createTemporaryStorageRoot() {
        try {
            return Files.createTempDirectory("cloud-storage-version-ui-");
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }
}
