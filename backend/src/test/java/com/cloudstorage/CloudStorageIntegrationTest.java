package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.handler;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cloudstorage.controller.mvc.HomeController;
import com.cloudstorage.dto.AuthRequests.ResetPasswordRequest;
import com.cloudstorage.dto.ProfileRequests.ChangePasswordRequest;
import com.cloudstorage.dto.FileResponse;
import com.cloudstorage.dto.FileVersionHistoryResponse;
import com.cloudstorage.dto.FileVersionResponse;
import com.cloudstorage.dto.FolderResponse;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.FileRecord;
import com.cloudstorage.model.FileVersionRecord;
import com.cloudstorage.model.UserAccount;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.repository.FileRepository;
import com.cloudstorage.repository.FileVersionRepository;
import com.cloudstorage.repository.FolderRepository;
import com.cloudstorage.repository.UserRepository;
import com.cloudstorage.repository.PasswordResetTokenRepository;
import com.cloudstorage.repository.entity.PasswordResetToken;
import com.cloudstorage.repository.entity.EmailChangeToken;
import com.cloudstorage.repository.EmailChangeTokenRepository;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileService;
import com.cloudstorage.service.FileReconciliationService;
import com.cloudstorage.service.FileVersionService;
import com.cloudstorage.service.FolderService;
import com.cloudstorage.service.StorageService;
import com.cloudstorage.service.PasswordResetService;
import com.cloudstorage.service.UserProfileService;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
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
import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.multipart.MultipartFile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class CloudStorageIntegrationTest {
    private static final Path STORAGE_ROOT = createTemporaryStorageRoot();

    private static final LocalSmtpInbox INBOX = new LocalSmtpInbox();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("cloud_storage_test")
            .withUsername("cloud_storage_test")
            .withPassword("integration-test-password");

    @Autowired private AuthService authService;
    @Autowired private FileService fileService;
    @Autowired private FileVersionService fileVersionService;
    @Autowired private FolderService folderService;
    @Autowired private FileRepository fileRepository;
    @Autowired private FileVersionRepository versionRepository;
    @Autowired private FolderRepository folderRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private FileReconciliationService reconciliation;
    @Autowired private StorageService storageService;
    @Autowired private AuthenticationManager authenticationManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Environment environment;
    @Autowired private WebApplicationContext webContext;

    @Autowired private PasswordResetService recovery;
    @Autowired private UserProfileService profiles;
    @Autowired private EmailChangeTokenRepository emailChangeTokens;
    @Autowired private PasswordResetTokenRepository resetTokens;
    @Autowired private ThreadPoolTaskExecutor passwordRecoveryExecutor;

    @AfterAll
    static void closeInbox() throws IOException {
        INBOX.close();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.storage.root", () -> STORAGE_ROOT.toString());
        registry.add("app.cors.allowed-origins", () -> "http://localhost:3000");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", INBOX::port);
        registry.add("spring.mail.properties[mail.smtp.auth]", () -> false);
        registry.add("spring.mail.properties[mail.smtp.starttls.enable]", () -> false);
        registry.add("spring.mail.properties[mail.smtp.starttls.required]", () -> false);
        registry.add("app.recovery.base-url", () -> "http://localhost:8080");
        registry.add("app.recovery.from", () -> "noreply@example.test");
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
    void passwordsAreHashedAndAuthenticationIsCaseInsensitive() {
        UserAccount user = authService.register("Alice@example.com", "correct horse battery staple");

        assertNotEquals("correct horse battery staple", user.passwordHash());
        var authentication = authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(
                        "ALICE@EXAMPLE.COM", "correct horse battery staple"));
        assertTrue(authentication.getPrincipal() instanceof UserPrincipal);
        assertEquals(user.id(), ((UserPrincipal) authentication.getPrincipal()).id());
        assertThrows(BadCredentialsException.class, () -> authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated("alice@example.com", "wrong password")));
        assertThrows(ApiException.class,
                () -> authService.register("ALICE@example.com", "another correct password"));
    }

    @Test
    void sessionApiRequiresCsrfAndLogoutInvalidatesTheSession() throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        HttpResponse<String> csrfResponse = send(client, request("/api/auth/csrf", "GET", null, null));
        assertEquals(200, csrfResponse.statusCode());
        Matcher tokenMatcher = Pattern.compile("\\\"token\\\":\\\"([^\\\"]+)\\\"")
                .matcher(csrfResponse.body());
        assertTrue(tokenMatcher.find());
        String csrfToken = tokenMatcher.group(1);

        HttpResponse<String> missingCsrf = send(client, request("/api/auth/register", "POST", null,
                "{\"email\":\"web@example.com\",\"password\":\"a sufficiently long password\"}"));
        assertEquals(403, missingCsrf.statusCode());

        HttpResponse<String> registration = send(client, request("/api/auth/register", "POST", csrfToken,
                "{\"email\":\"web@example.com\",\"password\":\"a sufficiently long password\"}"));
        assertEquals(201, registration.statusCode());
        assertEquals(401, send(client, request("/api/files", "GET", null, null)).statusCode());

        HttpResponse<String> login = send(client, request("/api/auth/login", "POST", csrfToken,
                "{\"email\":\"web@example.com\",\"password\":\"a sufficiently long password\"}"));
        assertEquals(200, login.statusCode());
        String anonymousCookie = csrfResponse.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        String authenticatedCookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        assertNotEquals(anonymousCookie, authenticatedCookie);
        var stale = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/users/me"))
                .header("Cookie", anonymousCookie).GET().build();
        assertEquals(401, send(HttpClient.newHttpClient(), stale).statusCode());
        HttpResponse<String> authenticatedCsrf = send(client, request("/api/auth/csrf", "GET", null, null));
        Matcher authenticatedTokenMatcher = Pattern.compile("\\\"token\\\":\\\"([^\\\"]+)\\\"")
                .matcher(authenticatedCsrf.body());
        assertTrue(authenticatedTokenMatcher.find());
        String authenticatedToken = authenticatedTokenMatcher.group(1);
        assertEquals(200, send(client, request("/api/users/me", "GET", null, null)).statusCode());

        HttpResponse<String> logout = send(client, request("/api/auth/logout", "POST", authenticatedToken, ""));
        assertEquals(204, logout.statusCode());
        assertEquals(401, send(client, request("/api/users/me", "GET", null, null)).statusCode());
    }

    @Test
    void uploadPreservesBinaryBytesAndAnotherAccountCannotReadThem() throws Exception {
        UserAccount alice = user("alice@example.com");
        UserAccount bob = user("bob@example.com");
        byte[] original = new byte[] {0, 1, 2, (byte) 0xff, '\n', '\r', 0, (byte) 0x80};

        FileResponse uploaded = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "report.bin", "application/octet-stream", original));

        assertEquals("report.bin", uploaded.name());
        assertEquals(original.length, uploaded.sizeBytes());
        assertEquals(sha256(original), uploaded.sha256());
        assertArrayEquals(original, download(uploaded.id(), alice.id()));
        assertEquals(List.of(uploaded), fileService.list(alice.id(), null));
        assertTrue(fileService.list(bob.id(), null).isEmpty());
        assertEquals(404, assertThrows(ApiException.class, () -> fileService.get(uploaded.id(), bob.id()))
                .status().value());
    }

    @Test
    void completedBytesRemainReadableAfterStorageServiceReinitialization() throws Exception {
        UserAccount alice = user("alice@example.com");
        byte[] original = new byte[4096];
        for (int index = 0; index < original.length; index++) {
            original[index] = (byte) (index * 31);
        }
        FileResponse uploaded = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "payload.dat", "application/octet-stream", original));
        FileRecord record = fileRepository.findReadyOwned(uploaded.id(), alice.id()).orElseThrow();

        StorageService restartedStorage = new StorageService(STORAGE_ROOT.toString());
        try (InputStream input = restartedStorage.retrieve(record.storageKey())) {
            assertArrayEquals(original, input.readAllBytes());
        }
    }

    @Test
    void incompleteUploadIsNotListedAndLeavesNoStoredObject() throws IOException {
        UserAccount alice = user("alice@example.com");

        ApiException failure = assertThrows(ApiException.class,
                () -> fileService.upload(alice.id(), null, new TruncatedMultipartFile()));

        assertEquals(400, failure.status().value());
        assertTrue(fileService.list(alice.id(), null).isEmpty());
        assertTrue(storageKeys().isEmpty());
    }

    @Test
    void fileHistoryKeepsImmutableBytesAndRestoreCreatesANewVersion() throws Exception {
        UserAccount alice = user("version-owner@example.com");
        byte[] v1Bytes = new byte[] {0, 1, 2, (byte) 0xff, 4};
        byte[] v2Bytes = new byte[] {5, 6, 7, 8};
        byte[] v3Bytes = new byte[] {9, 10, 0, 11, 12, 13};
        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "history.bin", "application/octet-stream", v1Bytes));

        FileVersionHistoryResponse v1History = fileVersionService.list(file.id(), alice.id());
        assertEquals(1, v1History.currentVersionNumber());
        assertEquals(1, v1History.versions().size());
        assertTrue(v1History.versions().getFirst().current());
        assertEquals(sha256(v1Bytes), v1History.versions().getFirst().sha256());

        FileVersionResponse v2 = fileVersionService.upload(file.id(), alice.id(), v1History.currentEtag(),
                new MockMultipartFile("file", "history.bin", "application/octet-stream", v2Bytes), "second revision");
        FileVersionHistoryResponse v2History = fileVersionService.list(file.id(), alice.id());
        FileVersionResponse v3 = fileVersionService.upload(file.id(), alice.id(), v2History.currentEtag(),
                new MockMultipartFile("file", "history.bin", "application/octet-stream", v3Bytes), "third revision");

        assertEquals(2, v2.versionNumber());
        assertEquals(sha256(v2Bytes), v2.sha256());
        assertEquals(3, v3.versionNumber());
        assertEquals(sha256(v3Bytes), v3.sha256());
        assertNotEquals(v2.id(), v3.id());
        assertEquals(3, fileVersionService.list(file.id(), alice.id()).versions().size());
        assertArrayEquals(v1Bytes, downloadVersion(file.id(), 1, alice.id()));
        assertArrayEquals(v2Bytes, downloadVersion(file.id(), 2, alice.id()));
        assertArrayEquals(v3Bytes, downloadVersion(file.id(), 3, alice.id()));
        assertThrows(DataAccessException.class, () -> jdbc.update("""
                UPDATE file_versions SET change_message = 'rewritten'
                WHERE file_id = ? AND version_number = 1
                """, file.id()));
        assertThrows(DataAccessException.class, () -> jdbc.update("""
                DELETE FROM file_versions WHERE file_id = ? AND version_number = 1
                """, file.id()));
        assertEquals(3, fileVersionService.list(file.id(), alice.id()).versions().size());

        FileVersionResponse v4 = fileVersionService.restore(file.id(), 1, alice.id(),
                fileVersionService.list(file.id(), alice.id()).currentEtag(), null);
        FileVersionHistoryResponse restoredHistory = fileVersionService.list(file.id(), alice.id());
        assertEquals(4, v4.versionNumber());
        assertEquals(sha256(v1Bytes), v4.sha256());
        assertEquals(4, restoredHistory.currentVersionNumber());
        assertEquals(4, restoredHistory.versions().size());
        assertEquals(v4.id(), restoredHistory.versions().getLast().id());
        assertTrue(restoredHistory.versions().getLast().current());
        assertArrayEquals(v1Bytes, downloadVersion(file.id(), 1, alice.id()));
        assertArrayEquals(v1Bytes, downloadVersion(file.id(), 4, alice.id()));
    }

    @Test
    void versionUpdatesRejectStaleTagsAndConcurrentReservations() throws Exception {
        UserAccount alice = user("version-concurrency@example.com");
        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "concurrent.bin", "application/octet-stream", new byte[] {1}));
        String firstTag = fileVersionService.list(file.id(), alice.id()).currentEtag();
        FileVersionResponse second = fileVersionService.upload(file.id(), alice.id(), firstTag,
                new MockMultipartFile("file", "concurrent.bin", "application/octet-stream", new byte[] {2}), null);

        ApiException stale = assertThrows(ApiException.class, () -> fileVersionService.upload(file.id(), alice.id(),
                firstTag, new MockMultipartFile("file", "concurrent.bin", "application/octet-stream",
                        new byte[] {3}), null));
        assertEquals(412, stale.status().value());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        BlockingMultipartFile blockedUpload = new BlockingMultipartFile(new byte[] {4, 5, 6});
        try {
            Future<FileVersionResponse> firstConcurrent = executor.submit(() -> fileVersionService.upload(
                    file.id(), alice.id(), fileVersionService.list(file.id(), alice.id()).currentEtag(),
                    blockedUpload, "reserved first"));
            assertTrue(blockedUpload.readStarted.await(5, TimeUnit.SECONDS));

            ApiException duplicate = assertThrows(ApiException.class, () -> fileVersionService.upload(
                    file.id(), alice.id(), fileVersionService.list(file.id(), alice.id()).currentEtag(),
                    new MockMultipartFile("file", "concurrent.bin", "application/octet-stream", new byte[] {7}),
                    "duplicate while first upload is pending"));
            assertEquals(409, duplicate.status().value());
            blockedUpload.releaseRead.countDown();
            assertEquals(3, firstConcurrent.get(10, TimeUnit.SECONDS).versionNumber());
        } finally {
            blockedUpload.releaseRead.countDown();
            executor.shutdownNow();
        }

        FileVersionHistoryResponse history = fileVersionService.list(file.id(), alice.id());
        assertEquals(3, history.currentVersionNumber());
        assertEquals(3, history.versions().size());
        assertEquals(sha256(new byte[] {2}), second.sha256());
    }

    @Test
    void failedRevisionUploadLeavesCurrentHistoryAndObjectsIntact() throws Exception {
        UserAccount alice = user("version-failure@example.com");
        byte[] original = new byte[] {1, 2, 3, 4};
        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "stable.bin", "application/octet-stream", original));
        String etag = fileVersionService.list(file.id(), alice.id()).currentEtag();

        ApiException failure = assertThrows(ApiException.class, () -> fileVersionService.upload(file.id(), alice.id(),
                etag, new TruncatedMultipartFile(), "incomplete replacement"));

        assertEquals(400, failure.status().value());
        FileVersionHistoryResponse history = fileVersionService.list(file.id(), alice.id());
        assertEquals(1, history.currentVersionNumber());
        assertEquals(1, history.versions().size());
        assertArrayEquals(original, downloadVersion(file.id(), 1, alice.id()));
        assertEquals(1, storageKeys().size());
    }

    @Test
    void wholeFileDeletionRemovesItsHistoryThroughTheExistingLifecycle() throws Exception {
        UserAccount alice = user("version-delete@example.com");
        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "delete.bin", "application/octet-stream", new byte[] {1}));
        String currentEtag = fileVersionService.list(file.id(), alice.id()).currentEtag();
        fileVersionService.upload(file.id(), alice.id(), currentEtag,
                new MockMultipartFile("file", "delete.bin", "application/octet-stream", new byte[] {2}), null);
        assertEquals(2, storageKeys().size());

        fileService.delete(file.id(), alice.id());

        assertTrue(fileService.list(alice.id(), null).isEmpty());
        assertEquals(0, storageKeys().size());
        assertEquals(404, assertThrows(ApiException.class,
                () -> fileVersionService.list(file.id(), alice.id())).status().value());
    }

    @Test
    void versionHistoryAndDownloadsAreOwnerScopedAndRequireAuthentication() throws Exception {
        UserAccount alice = user("history-private@example.com");
        UserAccount bob = user("history-other@example.com");
        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "private.bin", "application/octet-stream", new byte[] {1, 2}));

        assertEquals(404, assertThrows(ApiException.class,
                () -> fileVersionService.list(file.id(), bob.id())).status().value());
        assertEquals(404, assertThrows(ApiException.class,
                () -> fileVersionService.openDownload(file.id(), 1, bob.id())).status().value());
        assertEquals(404, assertThrows(ApiException.class,
                () -> fileVersionService.restore(file.id(), 1, bob.id(),
                        FileVersionService.etag(file.id(), 1), null)).status().value());

        HttpClient anonymous = HttpClient.newHttpClient();
        HttpResponse<String> response = send(anonymous,
                request("/api/files/" + file.id() + "/versions", "GET", null, null));
        assertEquals(401, response.statusCode());
    }

    @Test
    void versionHttpEndpointsUseIfMatchAndReturnHistoricalBytes() throws Exception {
        UserAccount alice = user("version-api@example.com");
        byte[] original = new byte[] {1, 2, 3};
        byte[] replacement = new byte[] {4, 5, 0, 6};
        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "api.bin", "application/octet-stream", original));
        AuthenticatedHttpClient authenticated = loginClient(alice.email(), "a sufficiently long test password");

        HttpResponse<String> listed = send(authenticated.client(), request(
                "/api/files/" + file.id() + "/versions", "GET", null, null));
        assertEquals(200, listed.statusCode());
        String etag = listed.headers().firstValue("ETag").orElseThrow();
        assertTrue(listed.body().contains("\"currentVersionNumber\":1"));

        HttpResponse<String> uploaded = authenticated.client().send(
                multipartRequest("/api/files/" + file.id() + "/versions", etag,
                        authenticated.csrfToken(), replacement), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, uploaded.statusCode());
        assertEquals(FileVersionService.etag(file.id(), 2), uploaded.headers().firstValue("ETag").orElseThrow());

        HttpResponse<byte[]> oldBytes = authenticated.client().send(HttpRequest.newBuilder(
                        URI.create(baseUrl() + "/api/files/" + file.id() + "/versions/1/download"))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, oldBytes.statusCode());
        assertArrayEquals(original, oldBytes.body());

        HttpRequest restore = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/files/" + file.id()
                        + "/versions/1/restore"))
                .header("X-CSRF-TOKEN", authenticated.csrfToken())
                .header("If-Match", FileVersionService.etag(file.id(), 2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"changeMessage\":\"restore v1\"}"))
                .build();
        HttpResponse<String> restored = authenticated.client().send(restore, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, restored.statusCode());
        assertTrue(restored.body().contains("\"versionNumber\":3"));
        assertEquals(FileVersionService.etag(file.id(), 3), restored.headers().firstValue("ETag").orElseThrow());
        HttpResponse<byte[]> restoredBytes = authenticated.client().send(HttpRequest.newBuilder(
                        URI.create(baseUrl() + "/api/files/" + file.id() + "/versions/3/download"))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, restoredBytes.statusCode());
        assertArrayEquals(original, restoredBytes.body());
    }

    @Test
    void filenamesCannotContainPathsAndRootFoldersAreOwnerScoped() {
        UserAccount alice = user("alice@example.com");
        UserAccount bob = user("bob@example.com");

        assertThrows(ApiException.class, () -> fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "../../server/config.properties", "text/plain", new byte[] {1})));

        FolderResponse aliceFolder = folderService.create(alice.id(), null, "private");
        assertThrows(ApiException.class, () -> fileService.upload(bob.id(), aliceFolder.id(),
                new MockMultipartFile("file", "secret.txt", "text/plain", new byte[] {1})));
        assertTrue(folderService.list(bob.id(), null).isEmpty());
    }

    @Test
    void folderMovesRejectCyclesAndNonemptyDeletion() {
        UserAccount alice = user("alice@example.com");
        FolderResponse parent = folderService.create(alice.id(), null, "parent");
        FolderResponse child = folderService.create(alice.id(), parent.id(), "child");

        ApiException cycle = assertThrows(ApiException.class,
                () -> folderService.patch(parent.id(), alice.id(), false, null, true, child.id()));
        assertEquals(409, cycle.status().value());

        ApiException nonempty = assertThrows(ApiException.class,
                () -> folderService.delete(parent.id(), alice.id()));
        assertEquals(409, nonempty.status().value());

        folderService.patch(child.id(), alice.id(), false, null, true, null);
        folderService.delete(parent.id(), alice.id());
        assertFalse(folderService.list(alice.id(), null).contains(parent));
    }

    @Test
    void sameNamedConcurrentUploadsReceiveDifferentIdsAndKeepTheirBytes() throws Exception {
        UserAccount alice = user("alice@example.com");
        byte[] firstBytes = new byte[] {1, 2, 3};
        byte[] secondBytes = new byte[] {4, 5, 6, 7};
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<FileResponse> first = executor.submit(() -> fileService.upload(alice.id(), null,
                    new MockMultipartFile("file", "same-name.bin", "application/octet-stream", firstBytes)));
            Future<FileResponse> second = executor.submit(() -> fileService.upload(alice.id(), null,
                    new MockMultipartFile("file", "same-name.bin", "application/octet-stream", secondBytes)));
            FileResponse firstUploaded = first.get();
            FileResponse secondUploaded = second.get();

            assertNotEquals(firstUploaded.id(), secondUploaded.id());
            assertArrayEquals(firstBytes, download(firstUploaded.id(), alice.id()));
            assertArrayEquals(secondBytes, download(secondUploaded.id(), alice.id()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void homeResolvesThymeleafAndRendersOwnerDataBeforeJavaScriptRuns() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(webContext).apply(springSecurity()).build();
        String anonymous = mvc.perform(get("/")).andExpect(status().isOk())
                .andExpect(handler().handlerType(HomeController.class))
                .andExpect(model().attributeDoesNotExist("currentUser"))
                .andExpect(view().name("auth/login")).andReturn().getResponse().getContentAsString();
        assertTrue(anonymous.contains("action=\"/login\""));
        assertFalse(anonymous.contains("id=\"app-view\""));

        UserAccount alice = user("mvc@example.com");
        UserAccount bob = user("other-mvc@example.com");
        FolderResponse folder = folderService.create(alice.id(), null, "Design folder");
        FolderResponse child = folderService.create(alice.id(), folder.id(), "Nested folder");
        fileService.upload(bob.id(), null, new MockMultipartFile("file", "private-bob.bin", null, new byte[]{8}));
        fileService.upload(alice.id(), null, new MockMultipartFile("file", "owner-root.bin", null, new byte[]{1}));
        byte[] bytes = {1, 2, 3};
        FileResponse file = fileService.upload(alice.id(), folder.id(),
                new MockMultipartFile("file", "<img onerror=alert(1)>.png", "image/png", bytes));

        UserPrincipal principal = new UserPrincipal(alice.id(), alice.email(), alice.passwordHash(), 0);
        var owner = SecurityMockMvcRequestPostProcessors.user(principal);
        String root = mvc.perform(get("/").with(owner)).andExpect(status().isOk())
                .andExpect(model().attribute("currentUser", authService.accountDetails(alice.id())))
                .andExpect(view().name("workspace/index")).andReturn().getResponse().getContentAsString();
        assertTrue(root.contains("mvc@example.com"));
        assertTrue(root.contains("owner-root.bin"));
        assertTrue(root.contains("/folders/" + folder.id()));
        assertFalse(root.contains("private-bob.bin"));
        assertFalse(root.contains(alice.passwordHash()));

        String nested = mvc.perform(get("/folders/{id}", folder.id()).with(owner))
                .andExpect(status().isOk()).andExpect(view().name("workspace/index"))
                .andReturn().getResponse().getContentAsString();
        assertTrue(nested.contains("Design folder"));
        assertTrue(nested.contains("Nested folder"));
        assertTrue(nested.contains("/folders/" + child.id()));
        assertTrue(nested.contains("/api/files/" + file.id() + "/download"));
        assertTrue(nested.contains("&lt;img onerror=alert(1)&gt;.png"));
        assertFalse(nested.contains("<img onerror=alert(1)>"));
        assertEquals(sha256(bytes), fileService.get(file.id(), alice.id()).sha256());
        assertArrayEquals(bytes, download(file.id(), alice.id()));

        mvc.perform(get("/files")).andExpect(status().isUnauthorized());
        mvc.perform(get("/folders/{id}", folder.id())).andExpect(status().isUnauthorized());
        mvc.perform(get("/folders/{id}", folder.id()).with(SecurityMockMvcRequestPostProcessors
                .user(new UserPrincipal(bob.id(), bob.email(), bob.passwordHash(), 0))))
                .andExpect(status().isNotFound());
    }

    @Test
    void protectedBrowserNavigationRedirectsOnlyToTheLocalLoginPage() throws Exception {
        HttpClient anonymous = HttpClient.newHttpClient();
        var page = send(anonymous, HttpRequest.newBuilder(
                        URI.create(baseUrl() + "/profile?next=https://example.invalid"))
                .header("Accept", "text/html").GET().build());
        assertEquals(302, page.statusCode());
        assertEquals("/login", URI.create(page.headers().firstValue("Location").orElseThrow()).getPath());
        var api = send(anonymous, HttpRequest.newBuilder(URI.create(baseUrl() + "/api/files"))
                .header("Accept", "text/html").GET().build());
        assertEquals(401, api.statusCode());
        assertTrue(api.body().contains("\"code\":\"unauthorized\""));
    }

    @Test
    void concurrentApiRegistrationPreservesNormalizedEmailUniqueness() throws Exception {
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        java.util.function.Function<String, java.util.concurrent.Callable<Integer>> register = email -> () -> {
            HttpClient client = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
            String csrf = csrfToken(send(client, request("/api/auth/csrf", "GET", null, null)).body());
            barrier.await(10, TimeUnit.SECONDS);
            var result = send(client, request("/api/auth/register", "POST", csrf,
                    "{\"email\":\"" + email + "\",\"password\":\"a sufficiently long test password\"}"));
            if (result.statusCode() == 409) {
                assertTrue(result.body().contains("\"code\":\"email_already_registered\""));
            }
            return result.statusCode();
        };
        long before = userRepository.count();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(register.apply(" Concurrent-Registration@example.test "));
            var second = pool.submit(register.apply("concurrent-registration@EXAMPLE.TEST"));
            assertEquals(java.util.Set.of(201, 409),
                    java.util.Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(before + 1, userRepository.count());
        assertTrue(userRepository.findByNormalizedEmail("concurrent-registration@example.test").isPresent());
        loginClient(" CONCURRENT-REGISTRATION@example.test ", "a sufficiently long test password");
    }

    @Test
    void renderedAuthFormsRegisterLoginAndLogoutWithSessionCsrf() throws Exception {
        HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String credentials = "email=browser%40example.com&password="
                + URLEncoder.encode("a sufficiently long test password", StandardCharsets.UTF_8);
        var registration = send(client, request("/register", "GET", null, null));
        assertEquals(200, registration.statusCode());
        assertTrue(registration.body().contains("action=\"/register\""));
        assertEquals(403, send(client, formRequest("/register", credentials)).statusCode());
        assertEquals(403, send(client, formRequest("/register", credentials + "&_csrf=invalid")).statusCode());
        String token = formToken(registration.body());
        var bad = send(client, formRequest("/register", "email=invalid&password=short&_csrf=" + token));
        assertEquals(400, bad.statusCode());
        assertTrue(bad.body().contains("Informe um e-mail válido."));
        var mismatch = send(client, formRequest("/register", credentials + "&confirmation=other&_csrf=" + token));
        assertEquals(400, mismatch.statusCode());
        assertTrue(mismatch.body().contains("As senhas não coincidem."));
        assertFalse(mismatch.body().contains("a sufficiently long test password"));
        assertTrue(userRepository.findByNormalizedEmail("browser@example.com").isEmpty());
        var registered = send(client, formRequest("/register", credentials + "&confirmation="
                + URLEncoder.encode("a sufficiently long test password", StandardCharsets.UTF_8) + "&_csrf=" + token));
        assertEquals(302, registered.statusCode());
        assertTrue(registered.headers().firstValue("Location").orElseThrow().endsWith("/files"));

        var workspace = send(client, request("/files", "GET", null, null));
        assertEquals(200, workspace.statusCode());
        assertTrue(workspace.body().contains("browser@example.com"));
        assertTrue(workspace.body().contains("Sua conta foi criada."));
        assertEquals(403, send(client, formRequest("/logout", "_csrf=" + token)).statusCode());
        assertEquals(403, send(client, formRequest("/logout", "")).statusCode());
        assertEquals(302, send(client, formRequest("/logout", "_csrf=" + formToken(workspace.body()))).statusCode());
        assertEquals(401, send(client, request("/files", "GET", null, null)).statusCode());

        var login = send(client, request("/login", "GET", null, null));
        assertEquals(200, login.statusCode());
        assertTrue(login.body().contains("action=\"/login\""));
        assertEquals(401, send(client, formRequest("/login",
                "email=browser%40example.com&password=wrong&_csrf=" + formToken(login.body()))).statusCode());
        assertEquals(302, send(client, formRequest("/login", credentials + "&_csrf=" + formToken(login.body())))
                .statusCode());
        assertEquals(200, send(client, request("/api/users/me", "GET", null, null)).statusCode());
    }

    @Test
    void languagePreferenceSurvivesNavigationAndLogoutAndLocalizesSecurityErrors() throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        var portuguese = send(client, request("/", "GET", null, null));
        assertEquals(200, portuguese.statusCode());
        assertTrue(portuguese.body().contains("lang=\"pt-BR\""));
        assertTrue(portuguese.body().contains("Entre no seu espaço"));

        var english = send(client, request("/login?lang=en", "GET", null, null));
        assertTrue(english.body().contains("lang=\"en\""));
        assertTrue(english.body().contains("Sign in to your space"));
        assertTrue(english.headers().firstValue("Set-Cookie").orElseThrow().contains("CLOUD_STORAGE_LOCALE=en"));
        assertTrue(send(client, request("/register?lang=fr-FR", "GET", null, null))
                .body().contains("Create your account"));
        assertTrue(send(client, request("/api/files", "GET", null, null))
                .body().contains("Authentication is required."));

        UserAccount account = user("locale@example.com");
        FolderResponse folder = folderService.create(account.id(), null, "Pasta & Folder");
        FileResponse file = fileService.upload(account.id(), folder.id(),
                new MockMultipartFile("file", "data & dados.bin", null, new byte[1536]));
        String credentials = "email=locale%40example.com&password="
                + URLEncoder.encode("a sufficiently long test password", StandardCharsets.UTF_8);
        var invalid = send(client, formRequest("/login",
                "email=locale%40example.com&password=wrong&_csrf=" + formToken(english.body())));
        assertEquals(401, invalid.statusCode());
        assertTrue(invalid.body().contains("The email or password is incorrect."));
        assertEquals(302, send(client, formRequest("/login", credentials + "&_csrf=" + formToken(english.body())))
                .statusCode());

        String folderPath = "/folders/" + folder.id();
        String englishFolder = send(client, request(folderPath, "GET", null, null)).body();
        assertTrue(englishFolder.contains("Last updated"));
        assertTrue(englishFolder.contains("1.5 KB"));
        assertTrue(englishFolder.contains("Rename data &amp; dados.bin"));
        var switched = send(client, request(folderPath + "?lang=pt-BR", "GET", null, null));
        assertEquals(200, switched.statusCode());
        assertTrue(switched.body().contains("Última atualização"));
        assertTrue(switched.body().contains("1,5 KB"));
        assertTrue(switched.body().contains(file.updatedAt().format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"))));
        assertTrue(switched.body().contains("data &amp; dados.bin"));
        assertTrue(switched.body().contains("Buscar nesta pasta"));
        assertTrue(switched.body().contains("Pasta criada."));
        assertTrue(send(client, request("/files", "GET", null, null)).body().contains("Meus arquivos"));
        assertEquals(302, send(client, formRequest("/logout", "_csrf=" + formToken(switched.body()))).statusCode());
        assertTrue(send(client, request("/login", "GET", null, null)).body().contains("Você saiu da sua conta."));
        var unauthorized = send(client, request("/api/files", "GET", null, null));
        assertEquals(401, unauthorized.statusCode());
        assertTrue(unauthorized.body().contains("\"code\":\"unauthorized\""));
        assertTrue(unauthorized.body().contains("Entre na sua conta para continuar."));
    }

    @Test
    void apiErrorsRespectLanguageHeadersAndFallBackFromUnsupportedCookies() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        var english = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/files"))
                .header("Accept-Language", "fr, en-US;q=0.9").build();
        assertTrue(send(client, english).body().contains("Authentication is required."));

        var invalidCookie = HttpRequest.newBuilder(URI.create(baseUrl() + "/login"))
                .header("Cookie", "CLOUD_STORAGE_LOCALE=fr-FR")
                .header("Accept-Language", "fr-FR").build();
        assertTrue(send(client, invalidCookie).body().contains("Entre no seu espaço"));

        UserAccount account = user("api-locale@example.com");
        var authenticated = loginClient(account.email(), "a sufficiently long test password");
        UUID missing = UUID.randomUUID();
        var missingFile = send(authenticated.client(), request("/api/files/" + missing, "GET", null, null));
        assertEquals(404, missingFile.statusCode());
        assertTrue(missingFile.body().contains("\"code\":\"file_not_found\""));
        assertTrue(missingFile.body().contains("O arquivo solicitado não foi encontrado."));

        var invalidPatch = send(authenticated.client(), request("/api/files/" + missing, "PATCH",
                authenticated.csrfToken(), "{\"folderId\":\"invalid\"}"));
        assertEquals(400, invalidPatch.statusCode());
        assertTrue(invalidPatch.body().contains("\"code\":\"invalid_patch\""));
        assertTrue(invalidPatch.body().contains("O campo folderId precisa ser um UUID ou null."));
    }

    private HttpRequest formRequest(String path, String body) {
        return HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String formToken(String html) {
        Matcher matcher = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(html);
        assertTrue(matcher.find(), "Thymeleaf POST form should include a CSRF input");
        return matcher.group(1);
    }

    @Test
    void folderContentsAndPatchKeepOwnershipAndRootMoveSemantics() throws Exception {
        UserAccount alice = user("owner@example.com");
        UserAccount bob = user("other@example.com");
        FolderResponse parent = folderService.create(alice.id(), null, "parent");
        FolderResponse child = folderService.create(alice.id(), parent.id(), "child");
        FileResponse file = fileService.upload(alice.id(), parent.id(),
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[]{1, 2}));
        var owner = loginClient(alice.email(), "a sufficiently long test password");
        var other = loginClient(bob.email(), "a sufficiently long test password");
        String contents = "/api/folders/" + parent.id() + "/contents";
        HttpResponse<String> listing = send(owner.client(), request(contents, "GET", null, null));
        assertEquals(200, listing.statusCode());
        assertTrue(listing.body().contains(child.id().toString()));
        assertTrue(listing.body().contains(file.id().toString()));
        assertEquals(404, send(other.client(), request(contents, "GET", null, null)).statusCode());

        String path = "/api/files/" + file.id();
        assertEquals(400, send(owner.client(), request(path, "PATCH", owner.csrfToken(), "{\"ownerId\":null}")).statusCode());
        assertEquals(200, send(owner.client(), request(path, "PATCH", owner.csrfToken(), "{\"name\":\"b.bin\"}")).statusCode());
        assertEquals(parent.id(), fileService.get(file.id(), alice.id()).folderId());
        assertEquals(200, send(owner.client(), request(path, "PATCH", owner.csrfToken(), "{\"folderId\":null}")).statusCode());
        assertTrue(fileService.list(alice.id(), null).stream().anyMatch(row -> row.id().equals(file.id())));
    }

    @Test
    void jpaPreservesTimestampsRelationshipsAndOwnerScopedWrites() {
        UserAccount owner = user("persistence@example.com");
        UserAccount other = user("other-persistence@example.com");
        assertEquals(owner, userRepository.findAccount(owner.id()).orElseThrow());
        assertEquals(owner.createdAt(), jdbc.queryForObject("select created_at from users where id = ?",
                OffsetDateTime.class, owner.id()));

        FolderResponse root = folderService.create(owner.id(), null, "Root");
        FolderResponse child = folderService.create(owner.id(), root.id(), "Child");
        assertEquals(List.of(root), folderService.list(owner.id(), null));
        assertEquals(List.of(child), folderService.list(owner.id(), root.id()));
        assertEquals(root.id(), folderRepository.findOwned(child.id(), owner.id()).orElseThrow().parentId());
        assertThrows(DataIntegrityViolationException.class,
                () -> folderRepository.create(UUID.randomUUID(), other.id(), root.id(), "Cross owner"));

        FileResponse created = fileService.upload(owner.id(), null,
                new MockMultipartFile("file", "mapping.bin", null, new byte[]{1, 2, 3}));
        assertEquals(List.of(created), fileService.list(owner.id(), null));
        FileRecord ready = fileRepository.findReadyOwned(created.id(), owner.id()).orElseThrow();
        assertEquals("ready", ready.status());
        assertEquals(created.createdAt(), ready.createdAt());
        assertEquals(ready.currentVersionId(),
                versionRepository.findCurrentReadyOwned(ready.id(), owner.id()).orElseThrow().id());
        assertEquals(0, fileRepository.renameReady(ready.id(), other.id(), "Unauthorized"));
        assertEquals(0, fileRepository.moveReady(ready.id(), other.id(), null));
        assertTrue(fileRepository.markDeleting(ready.id(), other.id()).isEmpty());
        assertEquals(0, folderRepository.rename(root.id(), other.id(), "Unauthorized"));
        assertEquals(0, folderRepository.move(root.id(), other.id(), null));
        assertEquals(0, folderRepository.deleteIfEmpty(child.id(), other.id()));

        FileResponse moved = fileService.patch(ready.id(), owner.id(), true, "moved.bin", true, child.id());
        assertEquals("moved.bin", moved.name());
        assertEquals(created.createdAt(), moved.createdAt());
        assertFalse(moved.updatedAt().isBefore(created.updatedAt()));
        assertTrue(fileService.list(owner.id(), null).isEmpty());
        assertEquals(List.of(moved), fileService.list(owner.id(), child.id()));
        assertThrows(DataIntegrityViolationException.class,
                () -> fileRepository.moveReady(ready.id(), owner.id(),
                        folderService.create(other.id(), null, "Other root").id()));
        assertEquals(child.id(), fileService.get(ready.id(), owner.id()).folderId());

        ApiException cycle = assertThrows(ApiException.class,
                () -> folderService.patch(root.id(), owner.id(), true, "Do not keep", true, child.id()));
        assertEquals("folder_cycle", cycle.code());
        assertEquals(root, folderService.get(root.id(), owner.id()));

        FolderResponse renamed = folderService.patch(child.id(), owner.id(), true, "Renamed", true, null);
        assertEquals("Renamed", renamed.name());
        assertEquals(child.createdAt(), renamed.createdAt());
        assertNull(renamed.parentId());
        assertEquals(409, assertThrows(ApiException.class, () -> folderService.delete(child.id(), owner.id()))
                .status().value());
    }

    @Test
    void startupReconciliationRemovesInterruptedRowsAndPreservesReadyFiles() throws Exception {
        UserAccount owner = user("reconcile@example.com");
        byte[] bytes = {1, 3, 5};
        FileResponse keep = fileService.upload(owner.id(), null,
                new MockMultipartFile("file", "keep.bin", null, bytes));
        FileResponse removed = fileService.upload(owner.id(), null,
                new MockMultipartFile("file", "deleting.bin", null, bytes));
        FileRecord deleting = fileRepository.markDeleting(removed.id(), owner.id()).orElseThrow();
        assertEquals("deleting", deleting.status());
        assertNull(deleting.currentVersionId());

        UUID abandonedId = UUID.randomUUID();
        UUID abandonedKey = UUID.randomUUID();
        fileRepository.createPending(new FileRecord(abandonedId, owner.id(), null, "abandoned.bin",
                abandonedKey, 0, "application/octet-stream", null, "pending", null, null, null));
        jdbc.update("update files set created_at = now() - interval '2 hours' where id = ?", abandonedId);
        UUID pendingRevision = UUID.randomUUID();
        UUID pendingKey = UUID.randomUUID();
        versionRepository.createPending(new FileVersionRecord(pendingRevision, keep.id(), 2, owner.id(),
                null, pendingKey, 0, null, null, "pending"));
        jdbc.update("update file_versions set created_at = now() - interval '2 hours' where id = ?", pendingRevision);
        Files.write(STORAGE_ROOT.resolve(abandonedKey.toString()), bytes);
        Files.write(STORAGE_ROOT.resolve(pendingKey.toString()), bytes);

        assertEquals(2, fileRepository.findNonReady().size());
        assertEquals(List.of(keep), fileService.list(owner.id(), null));
        reconciliation.run(null);

        assertTrue(fileRepository.findNonReady().isEmpty());
        assertFalse(versionRepository.existsById(pendingRevision));
        assertEquals(1, storageKeys().size());
        assertEquals(List.of(keep), fileService.list(owner.id(), null));
        assertEquals(sha256(bytes), fileService.get(keep.id(), owner.id()).sha256());
        assertArrayEquals(bytes, download(keep.id(), owner.id()));
    }

    @Test
    void recoveryUsesRealSmtpPreservesDataAndRevokesOnlyTheOwnersSessions() throws Exception {
        UserAccount owner = user("recover@example.com");
        UserAccount other = user("unrelated@example.com");
        FolderResponse folder = folderService.create(owner.id(), null, "Existing folder");
        byte[] bytes = {1, 2, 3, 0, -1};
        FileResponse file = fileService.upload(owner.id(), folder.id(),
                new MockMultipartFile("file", "existing.bin", null, bytes));
        var old = loginClient(owner.email(), "a sufficiently long test password");
        var anotherOld = loginClient(owner.email(), "a sufficiently long test password");
        var unrelated = loginClient(other.email(), "a sufficiently long test password");
        HttpClient browser = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        assertTrue(send(browser, request("/login?lang=en", "GET", null, null)).body().contains("Forgot your password?"));
        String form = send(browser, request("/forgot-password", "GET", null, null)).body();
        assertEquals(403, send(browser, formRequest("/forgot-password", "email=recover%40example.com")).statusCode());

        var unknown = send(browser, formRequest("/forgot-password",
                "email=unknown%40example.com&_csrf=" + formToken(form)));
        var unknownConfirmation = send(browser, request("/forgot-password", "GET", null, null));
        var known = send(browser, formRequest("/forgot-password",
                "email=RECOVER%40example.com&_csrf=" + formToken(unknownConfirmation.body())));
        assertEquals(302, known.statusCode());
        assertEquals(known.statusCode(), unknown.statusCode());
        assertEquals(known.headers().firstValue("Location"), unknown.headers().firstValue("Location"));
        var knownConfirmation = send(browser, request("/forgot-password", "GET", null, null));
        String confirmation = "If an account exists for this email address, password reset instructions will be sent.";
        assertTrue(knownConfirmation.body().contains(confirmation));
        assertTrue(unknownConfirmation.body().contains(confirmation));

        var email = INBOX.receive();
        assertEquals(owner.email(), email.getAllRecipients()[0].toString());
        assertEquals("Reset your Cloud Storage password", email.getSubject());
        String content = (String) email.getContent();
        assertTrue(content.contains("expires in 30 minutes"));
        URI link = URI.create(content.lines().filter(line -> line.startsWith("http")).findFirst().orElseThrow());
        assertEquals("localhost", link.getHost());
        assertEquals(8080, link.getPort());
        assertEquals("/reset-password", link.getPath());
        assertTrue(link.getRawQuery().contains("lang=en"));
        String token = resetToken(link);
        assertEquals(43, token.length());
        assertEquals(sha256(token.getBytes(StandardCharsets.US_ASCII)), jdbc.queryForObject(
                "select token_hash from password_reset_tokens where user_id = ?", String.class, owner.id()));
        assertFalse(knownConfirmation.body().contains(token));

        assertEquals(302, send(browser, formRequest("/forgot-password",
                "email=recover%40example.com&_csrf=" + formToken(knownConfirmation.body()))).statusCode());
        passwordRecoveryExecutor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertTrue(INBOX.isEmpty());
        assertEquals(1L, resetTokens.count());
        String otherToken = "C".repeat(43);
        seedToken(owner.id(), otherToken, Instant.now().minusSeconds(60), Instant.now().plusSeconds(600));
        seedEmailToken(owner.id(), "pending-recovery@example.com", "L".repeat(43), 0,
                Instant.now(), Instant.now().plusSeconds(600));

        String resetPath = link.getRawPath() + "?" + link.getRawQuery();
        var opened = send(browser, request(resetPath, "GET", null, null));
        assertEquals(200, opened.statusCode());
        assertEquals("no-referrer", opened.headers().firstValue("Referrer-Policy").orElseThrow());
        assertTrue(opened.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        assertEquals(200, send(browser, request(resetPath, "GET", null, null)).statusCode());
        assertEquals(403, send(browser, formRequest("/reset-password", "token=" + token)).statusCode());

        String newPassword = "a different recovery password";
        String encoded = URLEncoder.encode(newPassword, StandardCharsets.UTF_8);
        String formPrefix = "token=" + token + "&password=" + encoded + "&_csrf=" + formToken(opened.body());
        var mismatch = send(browser, formRequest("/reset-password", formPrefix + "&confirmation=different"));
        assertEquals(400, mismatch.statusCode());
        assertTrue(mismatch.body().contains("The passwords do not match."));
        assertFalse(mismatch.body().contains(newPassword));

        var reset = send(browser, formRequest("/reset-password", formPrefix + "&confirmation=" + encoded));
        assertEquals(302, reset.statusCode());
        assertTrue(reset.headers().firstValue("Location").orElseThrow().endsWith("/login"));
        assertFalse(reset.headers().firstValue("Location").orElseThrow().contains(token));
        assertEquals(401, send(browser, request("/api/users/me", "GET", null, null)).statusCode());
        assertEquals(400, send(browser, request(resetPath, "GET", null, null)).statusCode());
        assertFalse(recovery.isValid(otherToken));
        assertEquals(0, jdbc.queryForObject("select count(*) from email_change_tokens where user_id = ? and used_at is null",
                Integer.class, owner.id()));
        assertEquals(401, send(old.client(), request("/api/files", "GET", null, null)).statusCode());
        assertEquals(401, send(anotherOld.client(), request("/files", "GET", null, null)).statusCode());
        assertEquals(200, send(unrelated.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertThrows(BadCredentialsException.class, () -> authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(owner.email(), "a sufficiently long test password")));

        var newSession = loginClient(owner.email(), newPassword);
        assertTrue(send(newSession.client(), request("/api/users/me", "GET", null, null)).body().contains(owner.id().toString()));
        assertTrue(send(newSession.client(), request("/api/folders/" + folder.id() + "/contents", "GET", null, null))
                .body().contains(file.id().toString()));
        assertTrue(send(newSession.client(), request("/api/files/" + file.id() + "/versions", "GET", null, null))
                .body().contains(sha256(bytes)));
        var downloaded = newSession.client().send(request("/api/files/" + file.id() + "/download", "GET", null, null),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, downloaded.statusCode());
        assertArrayEquals(bytes, downloaded.body());
    }

    @Test
    void expiredTokensArePurgedAndConcurrentRedemptionsHaveOnlyOneWinner() throws Exception {
        UserAccount owner = user("race-recovery@example.com");
        String expired = "A".repeat(43);
        Instant now = Instant.now();
        seedToken(owner.id(), expired, now.minusSeconds(7200), now.minusSeconds(3600));
        assertFalse(recovery.isValid(expired));
        assertFalse(recovery.reset(expired, new ResetPasswordRequest("a valid long password", "a valid long password")));
        recovery.cleanup();
        assertEquals(0L, resetTokens.count());

        String token = "B".repeat(43);
        seedToken(owner.id(), token, now, now.plusSeconds(120));
        var start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> first = pool.submit(() -> {
                start.await();
                return recovery.reset(token, new ResetPasswordRequest("first proposed password", "first proposed password"));
            });
            Future<Boolean> second = pool.submit(() -> {
                start.await();
                return recovery.reset(token, new ResetPasswordRequest("second proposed password", "second proposed password"));
            });
            start.countDown();
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
        assertFalse(recovery.isValid(token));
        assertEquals(1L, userRepository.findCredentialVersion(owner.id()).orElseThrow());
    }

    @Test
    void profileIsPrivateAndDisplayNamesAreValidatedEscapedAndSessionSafe() throws Exception {
        UserAccount owner = user("profile-owner@example.com");
        UserAccount other = user("private-profile@example.com");
        var anonymous = HttpClient.newHttpClient();
        assertEquals(401, send(anonymous, request("/profile", "GET", null, null)).statusCode());
        assertEquals(401, send(anonymous, request("/profile/email/confirm", "GET", null, null)).statusCode());

        var session = loginClient(owner.email(), "a sufficiently long test password");
        var page = send(session.client(), request("/profile?lang=en&userId=" + other.id(), "GET", null, null));
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("My profile"));
        assertTrue(page.body().contains(owner.email()));
        assertFalse(page.body().contains(other.email()));
        assertFalse(page.body().contains(owner.passwordHash()));
        assertFalse(page.body().contains("credentialVersion"));
        assertNull(userRepository.findProfile(owner.id()).orElseThrow().displayName());
        String csrf = formToken(page.body());
        assertEquals(403, send(session.client(), formRequest("/profile", "displayName=Forbidden")).statusCode());

        String name = "Érica 🌱 <img onerror=alert(1)>";
        assertEquals(302, send(session.client(), formRequest("/profile",
                "displayName=" + encoded("  " + name + "  ") + "&userId=" + other.id() + "&_csrf=" + csrf)).statusCode());
        assertEquals(name, userRepository.findProfile(owner.id()).orElseThrow().displayName());
        assertNull(userRepository.findProfile(other.id()).orElseThrow().displayName());
        var saved = send(session.client(), request("/profile?lang=pt-BR", "GET", null, null));
        assertTrue(saved.body().contains("Meu perfil"));
        assertTrue(saved.body().contains("&lt;img onerror=alert(1)&gt;"));
        assertFalse(saved.body().contains("<img onerror=alert(1)>"));

        var longName = send(session.client(), formRequest("/profile", "displayName=" + "a".repeat(101) + "&_csrf=" + csrf));
        assertEquals(400, longName.statusCode());
        assertTrue(longName.body().contains("100 caracteres"));
        assertEquals(400, send(session.client(), formRequest("/profile", "displayName=A%0AB&_csrf=" + csrf)).statusCode());
        assertEquals(302, send(session.client(), formRequest("/profile", "displayName=+++&_csrf=" + csrf)).statusCode());
        assertNull(userRepository.findProfile(owner.id()).orElseThrow().displayName());
        assertEquals(200, send(session.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertEquals(0L, userRepository.findCredentialVersion(owner.id()).orElseThrow());
    }

    @Test
    void emailChangeRequiresMailboxAndSameAccountAndPreservesFilesAndAuthorship() throws Exception {
        String password = "a sufficiently long test password";
        UserAccount owner = user("profile-old@example.com");
        UserAccount other = user("profile-unrelated@example.com");
        FolderResponse folder = folderService.create(owner.id(), null, "Owned folder");
        byte[] bytes = {0, 3, -1, 17};
        FileResponse file = fileService.upload(owner.id(), folder.id(),
                new MockMultipartFile("file", "profile-owned.bin", null, bytes));

        var ownerSession = loginClient(owner.email(), password);
        var oldSession = loginClient(owner.email(), password);
        var otherSession = loginClient(other.email(), password);
        var page = send(ownerSession.client(), request("/profile?lang=pt-BR", "GET", null, null));
        String csrf = formToken(page.body());
        String current = "&currentPassword=" + encoded(password) + "&_csrf=" + csrf;
        assertEquals(403, send(ownerSession.client(), formRequest("/profile/email", "newEmail=ignored")).statusCode());
        var wrong = send(ownerSession.client(), formRequest("/profile/email",
                "newEmail=next%40example.com&currentPassword=wrong&_csrf=" + csrf));
        assertEquals(400, wrong.statusCode());
        assertTrue(wrong.body().contains("A senha atual está incorreta."));
        assertEquals(400, send(ownerSession.client(), formRequest("/profile/email", "newEmail=invalid" + current)).statusCode());
        assertEquals(409, send(ownerSession.client(), formRequest("/profile/email",
                "newEmail=" + encoded(other.email().toUpperCase(java.util.Locale.ROOT)) + current)).statusCode());

        assertEquals(302, send(ownerSession.client(), formRequest("/profile/email",
                "newEmail=NEXT%40example.com" + current)).statusCode());
        assertEquals(429, send(ownerSession.client(), formRequest("/profile/email",
                "newEmail=again%40example.com" + current)).statusCode());
        assertEquals(owner.email(), userRepository.findProfile(owner.id()).orElseThrow().email());
        assertEquals(200, send(oldSession.client(), request("/api/users/me", "GET", null, null)).statusCode());

        var delivery = INBOX.receive();
        assertEquals("next@example.com", delivery.getAllRecipients()[0].toString());
        assertEquals("Confirme a alteração de e-mail no Cloud Storage", delivery.getSubject());
        URI link = mailLink(delivery);
        assertEquals("localhost", link.getHost());
        assertEquals("/profile/email/confirm", link.getPath());
        assertTrue(link.getRawQuery().contains("lang=pt-BR"));
        String token = resetToken(link);
        assertEquals(sha256(token.getBytes(StandardCharsets.US_ASCII)), jdbc.queryForObject(
                "select token_hash from email_change_tokens where user_id = ?", String.class, owner.id()));
        assertFalse(recovery.isValid(token));

        Instant now = Instant.now();
        String resetSecret = "D".repeat(43);
        seedToken(owner.id(), resetSecret, now, now.plusSeconds(120));
        String expired = "E".repeat(43);
        seedEmailToken(owner.id(), "expired@example.com", expired, 0, now.minusSeconds(300), now.minusSeconds(20));
        String otherPending = "F".repeat(43);
        seedEmailToken(owner.id(), "other-pending@example.com", otherPending, 0, now, now.plusSeconds(120));

        String path = link.getRawPath() + "?" + link.getRawQuery();
        for (String rejected : List.of(resetSecret, expired, "invalid")) {
            assertEquals(400, send(ownerSession.client(),
                    request("/profile/email/confirm?token=" + rejected, "GET", null, null)).statusCode());
        }
        assertEquals(400, send(otherSession.client(), request(path, "GET", null, null)).statusCode());
        var verification = send(ownerSession.client(), request(path, "GET", null, null));
        assertEquals(200, verification.statusCode());
        assertEquals("no-referrer", verification.headers().firstValue("Referrer-Policy").orElseThrow());
        assertFalse(verification.body().contains(token));
        assertTrue(verification.body().contains("Confirme next@example.com"));
        assertEquals(owner.email(), userRepository.findProfile(owner.id()).orElseThrow().email());
        assertEquals(1, jdbc.queryForObject("select count(*) from email_change_tokens where token_hash = ? and used_at is null",
                Integer.class, sha256(token.getBytes(StandardCharsets.US_ASCII))));
        String challenge = confirmationId(verification.body());
        assertEquals(403, send(ownerSession.client(), formRequest("/profile/email/confirm",
                "confirmationId=" + challenge)).statusCode());
        assertEquals(400, send(otherSession.client(), formRequest("/profile/email/confirm",
                "confirmationId=" + challenge + "&_csrf=" + otherSession.csrfToken())).statusCode());
        var confirmed = send(ownerSession.client(), formRequest("/profile/email/confirm",
                "confirmationId=" + challenge + "&_csrf=" + formToken(verification.body())));
        assertEquals(302, confirmed.statusCode());
        assertTrue(confirmed.headers().firstValue("Location").orElseThrow().endsWith("/login"));
        assertFalse(confirmed.headers().firstValue("Location").orElseThrow().contains(token));
        var notification = INBOX.receive();
        assertEquals(owner.email(), notification.getAllRecipients()[0].toString());
        assertFalse(((String) notification.getContent()).contains(token));

        assertEquals(401, send(ownerSession.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertEquals(401, send(oldSession.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertEquals(200, send(otherSession.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertFalse(recovery.isValid(resetSecret));
        assertEquals(0, jdbc.queryForObject("select count(*) from email_change_tokens where user_id = ? and used_at is null",
                Integer.class, owner.id()));
        assertLoginRejected(owner.email(), password);

        var fresh = loginClient("next@example.com", password);
        var me = send(fresh.client(), request("/api/users/me", "GET", null, null));
        assertTrue(me.body().contains(owner.id().toString()));
        assertTrue(me.body().contains("next@example.com"));
        assertEquals(owner.createdAt(), userRepository.findProfile(owner.id()).orElseThrow().createdAt());
        assertFalse(me.body().contains("displayName"));
        assertEquals(400, send(fresh.client(), request(path, "GET", null, null)).statusCode());
        assertEquals(400, send(fresh.client(), request("/profile/email/confirm?token=" + otherPending, "GET", null, null)).statusCode());
        assertEquals(folder.id(), fileService.get(file.id(), owner.id()).folderId());
        assertEquals(sha256(bytes), fileService.get(file.id(), owner.id()).sha256());
        assertEquals(owner.id(), fileVersionService.list(file.id(), owner.id()).versions().getFirst().uploaderUserId());
        var download = fresh.client().send(request("/api/files/" + file.id() + "/download", "GET", null, null),
                HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(bytes, download.body());
    }

    @Test
    void passwordChangeChecksCurrentCredentialsAndRevokesSessionsAndBothTokenTypes() throws Exception {
        String oldPassword = "a sufficiently long test password";
        String replacement = "a different profile password";
        UserAccount owner = user("profile-password@example.com");
        UserAccount other = user("profile-other-session@example.com");
        var session = loginClient(owner.email(), oldPassword);
        var oldSession = loginClient(owner.email(), oldPassword);
        var unrelated = loginClient(other.email(), oldPassword);
        Instant now = Instant.now();
        seedToken(owner.id(), "G".repeat(43), now, now.plusSeconds(120));
        seedEmailToken(owner.id(), "next-password@example.com", "H".repeat(43), 0, now, now.plusSeconds(120));
        seedEmailToken(owner.id(), "stale-version@example.com", "I".repeat(43), -1, now, now.plusSeconds(120));
        assertEquals(400, send(session.client(), request("/profile/email/confirm?token=" + "I".repeat(43), "GET", null, null))
                .statusCode());
        String csrf = "&_csrf=" + session.csrfToken();
        assertEquals(403, send(session.client(), formRequest("/profile/password", "currentPassword=" + encoded(oldPassword))).statusCode());
        assertEquals(400, send(session.client(), formRequest("/profile/password",
                "currentPassword=" + encoded(oldPassword) + "&newPassword=short&confirmation=short" + csrf)).statusCode());
        var mismatch = send(session.client(), formRequest("/profile/password",
                "currentPassword=" + encoded(oldPassword) + "&newPassword=" + encoded(replacement) + "&confirmation=wrong" + csrf));
        assertEquals(400, mismatch.statusCode());
        assertTrue(mismatch.body().contains("As senhas não coincidem."));
        assertFalse(mismatch.body().contains(replacement));
        String proposed = "&newPassword=" + encoded(replacement) + "&confirmation=" + encoded(replacement);
        assertEquals(400, send(session.client(), formRequest("/profile/password", "currentPassword=wrong" + proposed + csrf)).statusCode());
        assertEquals(302, send(session.client(), formRequest("/profile/password",
                "currentPassword=" + encoded(oldPassword) + proposed + csrf)).statusCode());

        assertEquals(401, send(session.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertEquals(401, send(oldSession.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertEquals(200, send(unrelated.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertFalse(recovery.isValid("G".repeat(43)));
        assertEquals(0, jdbc.queryForObject("select count(*) from email_change_tokens where user_id = ? and used_at is null",
                Integer.class, owner.id()));
        assertLoginRejected(owner.email(), oldPassword);
        var fresh = loginClient(owner.email(), replacement);
        assertTrue(send(fresh.client(), request("/api/users/me", "GET", null, null)).body().contains(owner.id().toString()));
    }

    @Test
    void concurrentClaimsAndCredentialChangesHaveOnlyOneWinner() throws Exception {
        UserAccount left = user("profile-race-left@example.com");
        UserAccount right = user("profile-race-right@example.com");
        String shared = "profile-race-target@example.com";
        Instant now = Instant.now();
        String leftToken = "J".repeat(43);
        String rightToken = "K".repeat(43);
        seedEmailToken(left.id(), shared, leftToken, 0, now, now.plusSeconds(120));
        seedEmailToken(right.id(), shared, rightToken, 0, now, now.plusSeconds(120));
        UserPrincipal leftPrincipal = new UserPrincipal(left.id(), left.email(), null, 0);
        UserPrincipal rightPrincipal = new UserPrincipal(right.id(), right.email(), null, 0);
        var leftConfirmation = profiles.prepareConfirmation(leftPrincipal, leftToken).orElseThrow();
        var rightConfirmation = profiles.prepareConfirmation(rightPrincipal, rightToken).orElseThrow();

        var start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> a = pool.submit(() -> {
                start.await();
                return statusOf(() -> profiles.confirmEmailChange(leftPrincipal, leftConfirmation, java.util.Locale.ENGLISH));
            });
            Future<Integer> b = pool.submit(() -> {
                start.await();
                return statusOf(() -> profiles.confirmEmailChange(rightPrincipal, rightConfirmation, java.util.Locale.ENGLISH));
            });
            start.countDown();
            assertEquals(java.util.Set.of(200, 409), java.util.Set.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)));
        }
        INBOX.receive();
        assertEquals(1, jdbc.queryForObject("select count(*) from users where lower(email) = ?", Integer.class, shared));
        seedEmailToken(left.id(), "obsolete@example.com", "M".repeat(43), 0,
                now.minusSeconds(7200), now.minusSeconds(3600));
        profiles.cleanup();
        assertEquals(0, jdbc.queryForObject("select count(*) from email_change_tokens where new_email = ?",
                Integer.class, "obsolete@example.com"));

        UserAccount account = user("profile-password-race@example.com");
        UserPrincipal principal = new UserPrincipal(account.id(), account.email(), null, 0);
        var gate = new CountDownLatch(1);
        String current = "a sufficiently long test password";
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> a = pool.submit(() -> {
                gate.await();
                return statusOf(() -> profiles.changePassword(principal, new ChangePasswordRequest(current,
                        new ResetPasswordRequest("first alternative password", "first alternative password"))));
            });
            Future<Integer> b = pool.submit(() -> {
                gate.await();
                return statusOf(() -> profiles.changePassword(principal, new ChangePasswordRequest(current,
                        new ResetPasswordRequest("second alternative password", "second alternative password"))));
            });
            gate.countDown();
            assertEquals(java.util.Set.of(200, 401), java.util.Set.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)));
        }
        assertEquals(1L, userRepository.findCredentialVersion(account.id()).orElseThrow());
    }

    @Test
    void auditExpectedClientErrorsDoNotBecomeInternalErrors() throws Exception {
        UserAccount account = user("audit-errors@example.com");
        var session = loginClient(account.email(), "a sufficiently long test password");
        var missing = send(session.client(), request("/assets/audit-missing.css", "GET", null, null));
        var unsupported = send(session.client(), HttpRequest.newBuilder(URI.create(baseUrl() + "/api/folders"))
                .header("X-CSRF-TOKEN", session.csrfToken())
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("unsupported media test")).build());
        assertAll(
                () -> assertEquals(404, missing.statusCode(), "Missing static asset"),
                () -> assertEquals(415, unsupported.statusCode(), "Unsupported input media type"),
                () -> assertTrue(missing.body().contains("\"code\":\"resource_not_found\"")),
                () -> assertTrue(unsupported.body().contains("\"code\":\"unsupported_media_type\"")),
                () -> assertTrue(unsupported.headers().firstValue("Accept").orElseThrow().contains("application/json")));
    }

    @Test
    void missingAssetsAndRoutesReturnSanitizedLocalizedErrors() throws Exception {
        UserAccount account = user("task2-missing-paths@example.com");
        var client = loginClient(account.email(), "a sufficiently long test password").client();
        for (String path : java.util.List.of("/assets/task2-missing.css", "/assets/task2-missing.js",
                "/assets/task2-missing.png", "/task2-missing.ico", "/task2-missing-route")) {
            var missing = send(client, HttpRequest.newBuilder(URI.create(baseUrl() + path))
                    .header("Accept-Language", "en").GET().build());
            assertEquals(404, missing.statusCode(), path);
            assertTrue(missing.body().contains("\"code\":\"resource_not_found\""));
            assertTrue(missing.body().contains("The requested resource was not found."));
            assertFalse(missing.body().contains("NoResourceFoundException"));
            assertFalse(missing.body().contains(STORAGE_ROOT.toString()));
            assertFalse(missing.body().contains("\"trace\""));
        }
        var portuguese = send(client, HttpRequest.newBuilder(URI.create(baseUrl() + "/assets/task2-missing.css"))
                .header("Accept-Language", "pt-BR").GET().build());
        assertEquals(404, portuguese.statusCode());
        assertTrue(portuguese.body().contains("O recurso solicitado não foi encontrado."));
        var stylesheet = send(client, request("/assets/styles.css", "GET", null, null));
        assertEquals(200, stylesheet.statusCode());
        assertTrue(stylesheet.headers().firstValue("Content-Type").orElseThrow().startsWith("text/css"));
    }

    @Test
    void invalidMediaAndMethodPreserveHeadersAndDoNotWriteData() throws Exception {
        UserAccount account = user("task2-http-contract@example.com");
        var session = loginClient(account.email(), "a sufficiently long test password");
        long records = fileRepository.count();
        long folders = folderRepository.count();
        long objects;
        try (var paths = Files.walk(STORAGE_ROOT)) {
            objects = paths.filter(Files::isRegularFile).count();
        }
        var upload = send(session.client(), request("/api/files", "POST", session.csrfToken(), "{}"));
        assertEquals(415, upload.statusCode());
        assertTrue(upload.headers().firstValue("Accept").orElseThrow().contains("multipart/form-data"));
        assertTrue(upload.body().contains("\"code\":\"unsupported_media_type\""));
        var malformed = send(session.client(), request("/api/folders", "POST", session.csrfToken(), "{"));
        assertEquals(400, malformed.statusCode());
        var method = send(session.client(), request("/api/folders", "PUT", session.csrfToken(), null));
        assertEquals(405, method.statusCode());
        assertTrue(method.headers().firstValue("Allow").orElseThrow().contains("POST"));
        var responseType = send(session.client(), HttpRequest.newBuilder(URI.create(baseUrl() + "/api/folders"))
                .header("Accept", "image/png").GET().build());
        assertEquals(406, responseType.statusCode());
        assertEquals(records, fileRepository.count());
        assertEquals(folders, folderRepository.count());
        try (var paths = Files.walk(STORAGE_ROOT)) {
            assertEquals(objects, paths.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void browserErrorsRenderLocalizedHtmlWithoutChangingStatus() throws Exception {
        var mappings = webContext.getBean("requestMappingHandlerMapping",
                org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
        var mapping = org.springframework.web.servlet.mvc.method.RequestMappingInfo
                .paths("/task5-test-server-error").options(mappings.getBuilderConfiguration()).build();
        mappings.registerMapping(mapping, new BrowserFailureFixture(),
                BrowserFailureFixture.class.getMethod("fail"));
        try {
            UserAccount account = user("task5-browser-errors@example.test");
            var session = loginClient(account.email(), "a sufficiently long test password");
            for (var scenario : java.util.Map.of("/task5-missing-page", 404, "/task5-test-server-error", 500)
                    .entrySet()) {
                var response = send(session.client(), HttpRequest.newBuilder(URI.create(baseUrl() + scenario.getKey()))
                        .header("Accept", "text/html").header("Accept-Language", "en").GET().build());
                assertEquals(scenario.getValue().intValue(), response.statusCode());
                assertTrue(response.headers().firstValue("Content-Type").orElseThrow().contains("text/html"));
                assertTrue(response.body().contains("lang=\"en\""));
                assertTrue(response.body().contains(scenario.getValue() == 404
                        ? "The requested resource was not found." : "An unexpected server error occurred."));
                assertFalse(response.body().contains("task5-private-diagnostic"));
            }
        } finally {
            mappings.unregisterMapping(mapping);
        }
    }

    public static class BrowserFailureFixture {
        public void fail() {
            throw new IllegalStateException("task5-private-diagnostic");
        }
    }

    @Test
    void adviceKeepsOversizedAndUnexpectedFailuresDistinct() throws Exception {
        var advice = webContext.getBean(com.cloudstorage.exception.GlobalExceptionHandler.class);
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/task2-fixture");
        var oversized = advice.handleTooLarge(
                new org.springframework.web.multipart.MaxUploadSizeExceededException(1), request);
        assertEquals(413, oversized.getStatusCode().value());
        assertEquals("file_too_large", oversized.getBody().code());
        var unexpected = advice.handleUnexpected(new IllegalStateException("private-test-diagnostic"), request);
        assertEquals(500, unexpected.getStatusCode().value());
        assertEquals("internal_error", unexpected.getBody().code());
        assertFalse(unexpected.getBody().message().contains("private-test-diagnostic"));
    }

    @Test
    void auditNativeNoReferrerFormsAcceptValidCsrfSubmissions() throws Exception {
        UserAccount account = user("audit-native-forms@example.com");
        var authenticated = loginClient(account.email(), "a sufficiently long test password");
        var profile = send(authenticated.client(), request("/profile", "GET", null, null));
        assertEquals("no-referrer", profile.headers().firstValue("Referrer-Policy").orElseThrow());
        var profileSubmit = send(authenticated.client(), nativeNoReferrerForm("/profile",
                "displayName=Audit+Name&_csrf=" + formToken(profile.body())));

        HttpClient anonymous = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        var recoveryPage = send(anonymous, request("/forgot-password", "GET", null, null));
        assertEquals("no-referrer", recoveryPage.headers().firstValue("Referrer-Policy").orElseThrow());
        var recoverySubmit = send(anonymous, nativeNoReferrerForm("/forgot-password",
                "email=unknown-audit%40example.com&_csrf=" + formToken(recoveryPage.body())));
        assertAll(
                () -> assertEquals(302, profileSubmit.statusCode(), "Native profile POST with valid CSRF"),
                () -> assertEquals(302, recoverySubmit.statusCode(), "Native recovery POST with valid CSRF"));

        var missingCsrf = send(authenticated.client(), nativeNoReferrerForm("/profile",
                "displayName=Rejected"));
        var crossSite = send(authenticated.client(), nativeForm("/profile",
                "displayName=Rejected&_csrf=" + formToken(profile.body()), "null", "cross-site"));
        var differentOrigin = send(authenticated.client(), nativeForm("/profile",
                "displayName=Rejected&_csrf=" + formToken(profile.body()), "http://localhost:3000", "same-site"));
        assertAll(
                () -> assertEquals(403, missingCsrf.statusCode()),
                () -> assertTrue(missingCsrf.body().contains("\"code\":\"forbidden\"")),
                () -> assertEquals(403, crossSite.statusCode()),
                () -> assertEquals(403, differentOrigin.statusCode()),
                () -> assertEquals("Audit Name", userRepository.findProfile(account.id()).orElseThrow().displayName()));

        var apiPreflight = send(anonymous, HttpRequest.newBuilder(URI.create(baseUrl() + "/api/auth/login"))
                .header("Origin", "http://localhost:3000")
                .header("Access-Control-Request-Method", "POST")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build());
        assertEquals(200, apiPreflight.statusCode());
        assertEquals("http://localhost:3000",
                apiPreflight.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
        var opaqueOriginApi = send(anonymous, nativeNoReferrerForm("/api/auth/login",
                "_csrf=" + formToken(recoveryPage.body())));
        assertEquals(403, opaqueOriginApi.statusCode());
        assertTrue(opaqueOriginApi.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    private HttpRequest nativeNoReferrerForm(String path, String body) {
        return nativeForm(path, body, "null", "same-origin");
    }

    private HttpRequest nativeForm(String path, String body, String origin, String fetchSite) {
        return HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Origin", origin)
                .header("Sec-Fetch-Site", fetchSite)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    @Test
    void auditRejectedSmtpDeliveryPreservesCredentialsAndGenericConfirmation() throws Exception {
        UserAccount account = user("audit-mail-unavailable@example.com");
        HttpClient browser = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String form = send(browser, request("/forgot-password?lang=en", "GET", null, null)).body();
        INBOX.rejectNextMessage();
        assertEquals(302, send(browser, formRequest("/forgot-password",
                "email=" + encoded(account.email()) + "&_csrf=" + formToken(form))).statusCode());
        var confirmed = send(browser, request("/forgot-password", "GET", null, null));
        assertTrue(confirmed.body().contains("If an account exists for this email address"));
        passwordRecoveryExecutor.submit(() -> {}).get(8, TimeUnit.SECONDS);
        assertTrue(INBOX.isEmpty());
        assertEquals(0L, userRepository.findCredentialVersion(account.id()).orElseThrow());
        var session = loginClient(account.email(), "a sufficiently long test password");
        assertEquals(200, send(session.client(), request("/api/users/me", "GET", null, null)).statusCode());
    }

    @Test
    void auditRecoveryAndAuthenticatedPasswordChangeSerializeOnTheSameAccount() throws Exception {
        UserAccount account = user("audit-credential-race@example.com");
        String original = "a sufficiently long test password";
        String resetPassword = "the audit recovery password";
        String profilePassword = "the audit profile password";
        String resetSecret = "Q".repeat(43);
        Instant now = Instant.now();
        seedToken(account.id(), resetSecret, now, now.plusSeconds(120));
        var obsolete = loginClient(account.email(), original);
        UserPrincipal principal = new UserPrincipal(account.id(), account.email(), null, 0);
        CountDownLatch gate = new CountDownLatch(1);

        boolean resetWon;
        int profileStatus;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> reset = pool.submit(() -> {
                gate.await();
                return recovery.reset(resetSecret, new ResetPasswordRequest(resetPassword, resetPassword));
            });
            Future<Integer> profile = pool.submit(() -> {
                gate.await();
                return statusOf(() -> profiles.changePassword(principal,
                        new ChangePasswordRequest(original, new ResetPasswordRequest(profilePassword, profilePassword))));
            });
            gate.countDown();
            resetWon = reset.get(10, TimeUnit.SECONDS);
            profileStatus = profile.get(10, TimeUnit.SECONDS);
        }

        assertEquals(resetWon ? 401 : 200, profileStatus);
        assertEquals(1L, userRepository.findCredentialVersion(account.id()).orElseThrow());
        assertFalse(recovery.isValid(resetSecret));
        assertEquals(401, send(obsolete.client(), request("/api/users/me", "GET", null, null)).statusCode());
        assertLoginRejected(account.email(), original);
        assertLoginRejected(account.email(), resetWon ? profilePassword : resetPassword);
        var fresh = loginClient(account.email(), resetWon ? resetPassword : profilePassword);
        assertEquals(200, send(fresh.client(), request("/api/users/me", "GET", null, null)).statusCode());
    }

    private void seedEmailToken(UUID user, String email, String token, long version, Instant created, Instant expires)
            throws Exception {
        emailChangeTokens.saveAndFlush(new EmailChangeToken(user, email,
                sha256(token.getBytes(StandardCharsets.US_ASCII)), version, created, expires));
    }

    private static URI mailLink(jakarta.mail.internet.MimeMessage message) throws Exception {
        String content = (String) message.getContent();
        return URI.create(content.lines().filter(line -> line.startsWith("http")).findFirst().orElseThrow());
    }

    private static String confirmationId(String html) {
        Matcher matcher = Pattern.compile("name=\"confirmationId\" value=\"([a-f0-9-]{36})\"").matcher(html);
        assertTrue(matcher.find(), "Confirmation page must include an opaque form identifier");
        return matcher.group(1);
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void assertLoginRejected(String email, String password) {
        assertThrows(BadCredentialsException.class, () -> authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(email, password)));
    }

    private static int statusOf(Runnable action) {
        try {
            action.run();
            return 200;
        } catch (ApiException exception) {
            return exception.status().value();
        }
    }

    private String resetToken(URI link) {
        Matcher match = Pattern.compile("(?:^|&)token=([A-Za-z0-9_-]{43})(?:&|$)").matcher(link.getRawQuery());
        assertTrue(match.find(), "The email must contain a URL-safe reset secret");
        return match.group(1);
    }

    private void seedToken(UUID user, String token, Instant created, Instant expires) throws Exception {
        resetTokens.saveAndFlush(new PasswordResetToken(user, sha256(token.getBytes(StandardCharsets.US_ASCII)),
                created, expires));
    }

    private UserAccount user(String email) {
        return authService.register(email, "a sufficiently long test password");
    }

    private byte[] download(UUID fileId, UUID ownerId) throws IOException {
        FileService.DownloadFile download = fileService.openDownload(fileId, ownerId);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        fileService.writeDownload(download, output);
        return output.toByteArray();
    }

    private byte[] downloadVersion(UUID fileId, int versionNumber, UUID ownerId) throws IOException {
        FileVersionService.VersionDownload download = fileVersionService.openDownload(fileId, versionNumber, ownerId);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        fileVersionService.writeDownload(download, output);
        return output.toByteArray();
    }

    private java.util.Set<UUID> storageKeys() throws IOException {
        return storageService.listStoredKeys();
    }

    private HttpRequest request(String path, String method, String csrfToken, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + path));
        if (csrfToken != null) {
            builder.header("X-CSRF-TOKEN", csrfToken);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return builder.build();
    }

    private AuthenticatedHttpClient loginClient(String email, String password) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        HttpResponse<String> csrf = send(client, request("/api/auth/csrf", "GET", null, null));
        String token = csrfToken(csrf.body());
        HttpResponse<String> login = send(client, request("/api/auth/login", "POST", token,
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"));
        assertEquals(200, login.statusCode());
        HttpResponse<String> authenticatedCsrf = send(client, request("/api/auth/csrf", "GET", null, null));
        return new AuthenticatedHttpClient(client, csrfToken(authenticatedCsrf.body()));
    }

    private String csrfToken(String body) {
        Matcher matcher = Pattern.compile("\\\"token\\\":\\\"([^\\\"]+)\\\"").matcher(body);
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private HttpRequest multipartRequest(String path, String etag, String csrfToken, byte[] fileContent) {
        String boundary = "CloudStorageBoundary" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try {
            body.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"revision.bin\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(fileContent);
            body.write(("\r\n--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"changeMessage\"\r\n\r\nAPI test\r\n"
                    + "--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
        return HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("If-Match", etag)
                .header("X-CSRF-TOKEN", csrfToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
    }

    private String baseUrl() {
        int port = environment.getProperty("local.server.port", Integer.class);
        return "http://localhost:" + port;
    }

    private HttpResponse<String> send(HttpClient client, HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Path createTemporaryStorageRoot() {
        try {
            return Files.createTempDirectory("cloud-storage-test-");
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static final class TruncatedMultipartFile implements MultipartFile {
        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return "truncated.bin"; }
        @Override public String getContentType() { return "application/octet-stream"; }
        @Override public boolean isEmpty() { return false; }
        @Override public long getSize() { return 10; }
        @Override public byte[] getBytes() { return new byte[] {1, 2, 3}; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(getBytes()); }
        @Override public void transferTo(File destination) throws IOException {
            Files.write(destination.toPath(), getBytes());
        }
    }

    private static final class BlockingMultipartFile implements MultipartFile {
        private final byte[] content;
        private final CountDownLatch readStarted = new CountDownLatch(1);
        private final CountDownLatch releaseRead = new CountDownLatch(1);

        private BlockingMultipartFile(byte[] content) {
            this.content = content;
        }

        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return "concurrent.bin"; }
        @Override public String getContentType() { return "application/octet-stream"; }
        @Override public boolean isEmpty() { return false; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content.clone(); }
        @Override public InputStream getInputStream() {
            return new FilterInputStream(new ByteArrayInputStream(content)) {
                private boolean delayed;

                @Override
                public int read(byte[] bytes, int offset, int length) throws IOException {
                    if (!delayed) {
                        delayed = true;
                        readStarted.countDown();
                        try {
                            if (!releaseRead.await(5, TimeUnit.SECONDS)) {
                                throw new IOException("Timed out waiting for competing revision request");
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted while waiting for competing revision request", exception);
                        }
                    }
                    return super.read(bytes, offset, length);
                }
            };
        }
        @Override public void transferTo(File destination) throws IOException {
            Files.write(destination.toPath(), content);
        }
    }

    private record AuthenticatedHttpClient(HttpClient client, String csrfToken) {
    }
}
