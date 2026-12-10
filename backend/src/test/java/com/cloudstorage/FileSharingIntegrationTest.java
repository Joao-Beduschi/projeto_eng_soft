package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudstorage.dto.FileResponse;
import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.dto.FileVersionHistoryResponse;
import com.cloudstorage.dto.FileVersionResponse;
import com.cloudstorage.dto.FolderResponse;
import com.cloudstorage.dto.AuthRequests.ResetPasswordRequest;
import com.cloudstorage.dto.ProfileRequests.ChangePasswordRequest;
import com.cloudstorage.dto.ProfileRequests.UpdateProfileRequest;
import com.cloudstorage.dto.SharedFileResponse;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.model.UserAccount;
import com.cloudstorage.repository.FileShareRepository;
import com.cloudstorage.repository.UserRepository;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileAccessService;
import com.cloudstorage.service.FileService;
import com.cloudstorage.service.FileSharingService;
import com.cloudstorage.service.FileVersionService;
import com.cloudstorage.service.FolderService;
import com.cloudstorage.service.StorageService;
import com.cloudstorage.service.UserProfileService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.multipart.MultipartFile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class FileSharingIntegrationTest {
    private static final String PASSWORD = "a sufficiently long sharing password";
    private static final Path STORAGE_ROOT = createTemporaryStorageRoot();

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("cloud_storage_sharing_test")
            .withUsername("cloud_storage_test")
            .withPassword("integration-test-password");

    @Autowired private AuthService authService;
    @Autowired private FileService fileService;
    @Autowired private FileVersionService fileVersionService;
    @Autowired private FolderService folderService;
    @Autowired private FileSharingService fileSharingService;
    @Autowired private FileAccessService fileAccessService;
    @Autowired private FileShareRepository fileShareRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private UserProfileService userProfileService;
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
    void readOnlySharingEnforcesThreeAccountIsolationLifecycleAndRevocation() throws Exception {
        UserAccount alice = register("owner-a@example.com");
        UserAccount bob = register("recipient-b@example.com");
        UserAccount carol = register("unrelated-c@example.com");
        userProfileService.updateDisplayName(principal(alice), new UpdateProfileRequest("Alice Owner"));
        userProfileService.updateDisplayName(principal(bob), new UpdateProfileRequest("Bob Reader"));

        FolderResponse privateFolder = folderService.create(alice.id(), null, "Confidential");
        FolderResponse destinationFolder = folderService.create(alice.id(), null, "Archive");
        byte[] v1Bytes = "version-1-report-bytes-\u0000\u00ff".getBytes(StandardCharsets.ISO_8859_1);
        byte[] v2Bytes = "version-2-updated-report-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] siblingBytes = "private-sibling-file".getBytes(StandardCharsets.UTF_8);

        FileResponse sharedFile = fileService.upload(alice.id(), privateFolder.id(),
                new MockMultipartFile("file", "report.pdf", "application/pdf", v1Bytes));
        FileResponse siblingFile = fileService.upload(alice.id(), privateFolder.id(),
                new MockMultipartFile("file", "sibling.txt", "text/plain", siblingBytes));

        AuthenticatedHttpClient clientA = loginClient(alice.email());
        AuthenticatedHttpClient clientB = loginClient(bob.email());
        AuthenticatedHttpClient clientC = loginClient(carol.email());

        // Before sharing: B and C cannot read metadata, download, or versions.
        assertEquals(404, send(clientB.client(), request("/api/files/" + sharedFile.id(), "GET", null, null)).statusCode());
        assertEquals(404, sendBytes(clientB.client(), "/api/files/" + sharedFile.id() + "/download").statusCode());
        assertEquals(404, send(clientB.client(), request("/api/files/" + sharedFile.id() + "/versions", "GET", null, null)).statusCode());
        assertEquals(404, send(clientC.client(), request("/api/files/" + sharedFile.id(), "GET", null, null)).statusCode());
        assertEquals("[]", send(clientB.client(), request("/api/files/shared-with-me", "GET", null, null)).body());

        // CSRF and authentication checks.
        assertEquals(401, send(HttpClient.newHttpClient(),
                request("/api/files/shared-with-me", "GET", null, null)).statusCode());
        assertEquals(403, send(clientA.client(), request("/api/files/" + sharedFile.id() + "/shares",
                "POST", null, "{\"email\":\"recipient-b@example.com\"}")).statusCode());

        int storageKeysBeforeShare = storageService.listStoredKeys().size();

        // A shares file with B using mixed-case + surrounding whitespace email.
        HttpResponse<String> shareCreated = send(clientA.client(), request(
                "/api/files/" + sharedFile.id() + "/shares", "POST", clientA.csrfToken(),
                "{\"email\":\"  RECIPIENT-B@Example.COM  \"}"));
        assertEquals(201, shareCreated.statusCode());
        assertTrue(shareCreated.body().contains("\"permission\":\"VIEW\""));
        assertTrue(shareCreated.body().contains("\"recipientEmail\":\"recipient-b@example.com\""));
        assertTrue(shareCreated.body().contains("\"recipientDisplayName\":\"Bob Reader\""));

        // Sharing must not create any extra physical storage copy.
        assertEquals(storageKeysBeforeShare, storageService.listStoredKeys().size());

        // Verify actual PostgreSQL row in file_shares.
        UUID shareId = jdbc.queryForObject(
                "SELECT id FROM file_shares WHERE file_id = ? AND recipient_user_id = ?",
                UUID.class, sharedFile.id(), bob.id());
        assertNotNull(shareId);
        assertEquals("VIEW", jdbc.queryForObject(
                "SELECT permission FROM file_shares WHERE id = ?", String.class, shareId));
        assertEquals(alice.id(), jdbc.queryForObject(
                "SELECT owner_id FROM files WHERE id = ?", UUID.class, sharedFile.id()));

        // A lists shares; B and C cannot list shares.
        HttpResponse<String> ownerShares = send(clientA.client(), request(
                "/api/files/" + sharedFile.id() + "/shares", "GET", null, null));
        assertEquals(200, ownerShares.statusCode());
        assertTrue(ownerShares.body().contains(shareId.toString()));
        assertEquals(403, send(clientB.client(), request(
                "/api/files/" + sharedFile.id() + "/shares", "GET", null, null)).statusCode());
        assertEquals(404, send(clientC.client(), request(
                "/api/files/" + sharedFile.id() + "/shares", "GET", null, null)).statusCode());

        // B discovers the file in shared-with-me without leaking owner's private folder or sibling.
        List<SharedFileResponse> received = fileSharingService.listFilesSharedWithMe(bob.id());
        assertEquals(1, received.size());
        SharedFileResponse item = received.get(0);
        assertEquals(sharedFile.id(), item.fileId());
        assertEquals("report.pdf", item.name());
        assertEquals(v1Bytes.length, item.sizeBytes());
        assertEquals(SharePermission.VIEW, item.permission());
        assertEquals("owner-a@example.com", item.ownerEmail());
        assertEquals("Alice Owner", item.ownerDisplayName());
        assertEquals(1, item.currentVersionNumber());
        assertNotNull(item.sharedAt());

        HttpResponse<String> sharedListHttp = send(clientB.client(), request(
                "/api/files/shared-with-me", "GET", null, null));
        assertEquals(200, sharedListHttp.statusCode());
        assertTrue(sharedListHttp.body().contains(sharedFile.id().toString()));
        assertFalse(sharedListHttp.body().contains(privateFolder.id().toString()));
        assertFalse(sharedListHttp.body().contains("storageKey"));
        assertTrue(fileService.list(bob.id(), null).isEmpty());

        // B reads metadata (folderId hidden for non-owner) and downloads exact original bytes.
        FileResponse bMetadata = fileService.get(sharedFile.id(), bob.id());
        assertEquals("report.pdf", bMetadata.name());
        assertEquals(sha256(v1Bytes), bMetadata.sha256());
        assertNull(bMetadata.folderId());
        assertEquals(privateFolder.id(), fileService.get(sharedFile.id(), alice.id()).folderId());

        HttpResponse<byte[]> bDownload = sendBytes(clientB.client(), "/api/files/" + sharedFile.id() + "/download");
        assertEquals(200, bDownload.statusCode());
        assertArrayEquals(v1Bytes, bDownload.body());
        assertEquals(sha256(v1Bytes), sha256(bDownload.body()));

        // A's private folder and sibling remain inaccessible to B.
        assertEquals(404, send(clientB.client(), request(
                "/api/folders/" + privateFolder.id() + "/contents", "GET", null, null)).statusCode());
        assertEquals(404, send(clientB.client(), request(
                "/api/files/" + siblingFile.id(), "GET", null, null)).statusCode());

        // A creates version 2 and restores version 1 as version 3; B reads version history and historical bytes.
        String etag1 = fileVersionService.list(sharedFile.id(), alice.id()).currentEtag();
        fileVersionService.upload(sharedFile.id(), alice.id(), etag1,
                new MockMultipartFile("file", "report.pdf", "application/pdf", v2Bytes), "v2 update");
        String etag2 = fileVersionService.list(sharedFile.id(), alice.id()).currentEtag();
        fileVersionService.restore(sharedFile.id(), 1, alice.id(), etag2, "restore v1");

        FileVersionHistoryResponse bHistory = fileVersionService.list(sharedFile.id(), bob.id());
        assertEquals(3, bHistory.currentVersionNumber());
        assertEquals(3, bHistory.versions().size());
        assertArrayEquals(v1Bytes, downloadVersion(sharedFile.id(), 1, bob.id()));
        assertArrayEquals(v2Bytes, downloadVersion(sharedFile.id(), 2, bob.id()));
        assertArrayEquals(v1Bytes, downloadVersion(sharedFile.id(), 3, bob.id()));
        HttpResponse<byte[]> bV2Http = sendBytes(clientB.client(),
                "/api/files/" + sharedFile.id() + "/versions/2/download");
        assertEquals(200, bV2Http.statusCode());
        assertEquals(sha256(v2Bytes), sha256(bV2Http.body()));

        // Unrelated User C remains unauthorized for everything.
        assertEquals(404, send(clientC.client(), request("/api/files/" + sharedFile.id(), "GET", null, null)).statusCode());
        assertEquals(404, sendBytes(clientC.client(), "/api/files/" + sharedFile.id() + "/download").statusCode());
        assertEquals(404, send(clientC.client(), request("/api/files/" + sharedFile.id() + "/versions", "GET", null, null)).statusCode());
        assertEquals(404, sendBytes(clientC.client(), "/api/files/" + sharedFile.id() + "/versions/1/download").statusCode());
        assertEquals(404, send(clientC.client(), request("/api/files/" + sharedFile.id() + "/shares",
                "POST", clientC.csrfToken(), "{\"email\":\"recipient-b@example.com\"}")).statusCode());
        assertEquals(404, send(clientC.client(), request("/api/files/" + sharedFile.id() + "/shares/" + shareId,
                "DELETE", clientC.csrfToken(), null)).statusCode());
        assertTrue(fileSharingService.listFilesSharedWithMe(carol.id()).isEmpty());

        // B (VIEW only) cannot rename, move, delete, upload version, restore, re-share, or revoke.
        assertEquals(403, send(clientB.client(), request("/api/files/" + sharedFile.id(),
                "PATCH", clientB.csrfToken(), "{\"name\":\"hijacked.pdf\"}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + sharedFile.id(),
                "PATCH", clientB.csrfToken(), "{\"folderId\":null}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + sharedFile.id(),
                "DELETE", clientB.csrfToken(), null)).statusCode());
        assertEquals(403, clientB.client().send(multipartVersionRequest("/api/files/" + sharedFile.id() + "/versions",
                FileVersionService.etag(sharedFile.id(), 3), clientB.csrfToken(), new byte[] {9, 9}),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(403, send(clientB.client(), HttpRequest.newBuilder(
                        URI.create(baseUrl() + "/api/files/" + sharedFile.id() + "/versions/1/restore"))
                .header("X-CSRF-TOKEN", clientB.csrfToken())
                .header("If-Match", FileVersionService.etag(sharedFile.id(), 3))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build()).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + sharedFile.id() + "/shares",
                "POST", clientB.csrfToken(), "{\"email\":\"unrelated-c@example.com\"}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + sharedFile.id() + "/shares/" + shareId,
                "DELETE", clientB.csrfToken(), null)).statusCode());
        assertFalse(fileAccessService.canCreateVersion(bob.id(), sharedFile.id()));
        assertFalse(fileAccessService.canRestoreVersion(bob.id(), sharedFile.id()));
        assertFalse(fileAccessService.canManageSharing(bob.id(), sharedFile.id()));
        assertTrue(fileAccessService.canReadFile(bob.id(), sharedFile.id()));

        // A renames and moves the file without breaking B's share or exposing the new folder.
        fileService.patch(sharedFile.id(), alice.id(), true, "renamed-report.pdf", true, destinationFolder.id());
        assertEquals("renamed-report.pdf", fileService.get(sharedFile.id(), bob.id()).name());
        assertEquals("renamed-report.pdf", fileSharingService.listFilesSharedWithMe(bob.id()).get(0).name());
        assertEquals(404, send(clientB.client(), request(
                "/api/folders/" + destinationFolder.id() + "/contents", "GET", null, null)).statusCode());

        // Email changes preserve immutable account IDs and sharing relationships.
        jdbc.update("UPDATE users SET email = ? WHERE id = ?", "alice-new@example.com", alice.id());
        jdbc.update("UPDATE users SET email = ? WHERE id = ?", "bob-new@example.com", bob.id());
        assertEquals("alice-new@example.com", fileSharingService.listFilesSharedWithMe(bob.id()).get(0).ownerEmail());
        assertEquals("bob-new@example.com", fileSharingService.listFileShares(sharedFile.id(), alice.id()).get(0).recipientEmail());
        assertArrayEquals(v1Bytes, download(sharedFile.id(), bob.id()));

        // A revokes B's share -> B immediately loses access.
        HttpResponse<String> revoked = send(clientA.client(), request(
                "/api/files/" + sharedFile.id() + "/shares/" + shareId, "DELETE", clientA.csrfToken(), null));
        assertEquals(204, revoked.statusCode());
        assertTrue(fileSharingService.listFilesSharedWithMe(bob.id()).isEmpty());
        assertTrue(fileSharingService.listFileShares(sharedFile.id(), alice.id()).isEmpty());
        assertEquals(404, send(clientB.client(), request("/api/files/" + sharedFile.id(), "GET", null, null)).statusCode());
        assertEquals(404, sendBytes(clientB.client(), "/api/files/" + sharedFile.id() + "/download").statusCode());
        assertEquals(404, send(clientB.client(), request("/api/files/" + sharedFile.id() + "/versions", "GET", null, null)).statusCode());
        assertEquals(404, sendBytes(clientB.client(), "/api/files/" + sharedFile.id() + "/versions/1/download").statusCode());
    }

    @Test
    void sharingRejectsSelfShareDuplicatesConcurrencyManipulatedIdsAndCleansUpOnFileDelete() throws Exception {
        UserAccount alice = register("alice-sec@example.com");
        UserAccount bob = register("bob-sec@example.com");
        UserAccount carol = register("carol-sec@example.com");

        FileResponse file1 = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "one.bin", "application/octet-stream", new byte[] {1, 2, 3}));
        FileResponse file2 = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "two.bin", "application/octet-stream", new byte[] {4, 5, 6}));

        AuthenticatedHttpClient clientA = loginClient(alice.email());

        // Self-sharing rejected at service/API AND at PostgreSQL trigger level.
        HttpResponse<String> selfShare = send(clientA.client(), request(
                "/api/files/" + file1.id() + "/shares", "POST", clientA.csrfToken(),
                "{\"email\":\"ALICE-SEC@example.com\"}"));
        assertEquals(400, selfShare.statusCode());
        assertTrue(selfShare.body().contains("\"code\":\"cannot_share_with_self\""));
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO file_shares (id, file_id, recipient_user_id, permission) VALUES (?, ?, ?, 'VIEW')",
                UUID.randomUUID(), file1.id(), alice.id()));

        // Unregistered recipient returns sanitized 404.
        HttpResponse<String> unknownRecipient = send(clientA.client(), request(
                "/api/files/" + file1.id() + "/shares", "POST", clientA.csrfToken(),
                "{\"email\":\"nobody@example.com\"}"));
        assertEquals(404, unknownRecipient.statusCode());
        assertTrue(unknownRecipient.body().contains("\"code\":\"share_recipient_not_found\""));

        // Invalid email format rejected with 400.
        assertEquals(400, send(clientA.client(), request(
                "/api/files/" + file1.id() + "/shares", "POST", clientA.csrfToken(),
                "{\"email\":\"not-an-email\"}")).statusCode());

        // Concurrent duplicate share creation: exactly one 201 and one 409, one DB row.
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> first = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return statusOf(() -> fileSharingService.shareFile(file1.id(), "bob-sec@example.com", alice.id()));
            });
            Future<Integer> second = pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return statusOf(() -> fileSharingService.shareFile(file1.id(), "BOB-SEC@example.com", alice.id()));
            });
            assertEquals(Set.of(200, 409), Set.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)));
        }
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM file_shares WHERE file_id = ? AND recipient_user_id = ?",
                Long.class, file1.id(), bob.id()));

        // Sequential duplicate share rejected with 409.
        HttpResponse<String> duplicate = send(clientA.client(), request(
                "/api/files/" + file1.id() + "/shares", "POST", clientA.csrfToken(),
                "{\"email\":\"bob-sec@example.com\"}"));
        assertEquals(409, duplicate.statusCode());
        assertTrue(duplicate.body().contains("\"code\":\"file_already_shared\""));

        // Share ID manipulation across different files is rejected and leaves file1's share intact.
        FileShareResponse file1Share = fileSharingService.listFileShares(file1.id(), alice.id()).get(0);
        HttpResponse<String> crossFileRevoke = send(clientA.client(), request(
                "/api/files/" + file2.id() + "/shares/" + file1Share.id(), "DELETE", clientA.csrfToken(), null));
        assertEquals(404, crossFileRevoke.statusCode());
        assertTrue(crossFileRevoke.body().contains("\"code\":\"file_share_not_found\""));
        assertEquals(1, fileSharingService.listFileShares(file1.id(), alice.id()).size());

        // Deleting a shared file safely removes all associated shares and blocks subsequent access.
        fileSharingService.shareFile(file1.id(), carol.email(), alice.id());
        assertEquals(2L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM file_shares WHERE file_id = ?", Long.class, file1.id()));

        fileService.delete(file1.id(), alice.id());

        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM file_shares WHERE file_id = ?", Long.class, file1.id()));
        assertTrue(fileSharingService.listFilesSharedWithMe(bob.id()).isEmpty());
        assertTrue(fileSharingService.listFilesSharedWithMe(carol.id()).isEmpty());
        assertEquals(404, assertThrows(ApiException.class, () -> fileService.get(file1.id(), bob.id())).status().value());
    }

    @Test
    void sharesSurviveApplicationRestartWithExactBytes() throws Exception {
        UserAccount alice = register("restart-owner@example.com");
        UserAccount bob = register("restart-recipient@example.com");
        byte[] content = "persistent-shared-payload-bytes".getBytes(StandardCharsets.UTF_8);

        FileResponse uploaded = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "persistent.txt", "text/plain", content));
        FileShareResponse share = fileSharingService.shareFile(uploaded.id(), bob.email(), alice.id());
        assertEquals(SharePermission.VIEW, share.permission());

        // Start a brand-new Spring application context against the same PostgreSQL DB and storage root.
        try (ConfigurableApplicationContext restarted = new SpringApplication(CloudStorageApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--app.storage.root=" + STORAGE_ROOT,
                "--app.cors.allowed-origins=http://localhost:3000")) {
            FileSharingService restartedSharing = restarted.getBean(FileSharingService.class);
            FileService restartedFiles = restarted.getBean(FileService.class);

            List<SharedFileResponse> sharedWithBob = restartedSharing.listFilesSharedWithMe(bob.id());
            assertEquals(1, sharedWithBob.size());
            assertEquals(uploaded.id(), sharedWithBob.get(0).fileId());
            assertEquals(SharePermission.VIEW, sharedWithBob.get(0).permission());

            FileService.DownloadFile download = restartedFiles.openDownload(uploaded.id(), bob.id());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            restartedFiles.writeDownload(download, bytes);
            assertArrayEquals(content, bytes.toByteArray());
            assertEquals(sha256(content), sha256(bytes.toByteArray()));
        }
    }

    @Test
    void permissionLifecycleSupportsViewUpgradeToEditCollaborativeVersioningRestoreDowngradeAndRevocation()
            throws Exception {
        UserAccount alice = register("perm-owner-a@example.com");
        UserAccount bob = register("perm-editor-b@example.com");
        UserAccount carol = register("perm-unrelated-c@example.com");

        byte[] v1Bytes = "v1-original-by-owner-a".getBytes(StandardCharsets.UTF_8);
        byte[] v2Bytes = "v2-edited-by-recipient-b".getBytes(StandardCharsets.UTF_8);
        byte[] v3Bytes = "v3-edited-by-owner-a".getBytes(StandardCharsets.UTF_8);

        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "collab.txt", "text/plain", v1Bytes));

        AuthenticatedHttpClient clientA = loginClient(alice.email());
        AuthenticatedHttpClient clientB = loginClient(bob.email());
        AuthenticatedHttpClient clientC = loginClient(carol.email());

        // 1. A shares with B as VIEW (omitting permission preserves Task 8 backward-compatible VIEW default).
        HttpResponse<String> createdShare = send(clientA.client(), request(
                "/api/files/" + file.id() + "/shares", "POST", clientA.csrfToken(),
                "{\"email\":\"" + bob.email() + "\"}"));
        assertEquals(201, createdShare.statusCode());
        assertTrue(createdShare.body().contains("\"permission\":\"VIEW\""));
        UUID shareId = fileSharingService.listFileShares(file.id(), alice.id()).get(0).id();

        // 2. B downloads file; B cannot upload a new version or restore while VIEW.
        HttpResponse<byte[]> v1Download = sendBytes(clientB.client(), "/api/files/" + file.id() + "/download");
        assertEquals(200, v1Download.statusCode());
        assertEquals(sha256(v1Bytes), sha256(v1Download.body()));
        assertEquals(403, clientB.client().send(multipartVersionRequest("/api/files/" + file.id() + "/versions",
                FileVersionService.etag(file.id(), 1), clientB.csrfToken(), v2Bytes),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(403, send(clientB.client(), restoreRequest(file.id(), 1, 1, clientB.csrfToken())).statusCode());

        // 3. Invalid permissions and unauthorized permission updates are rejected.
        assertEquals(400, send(clientA.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "PATCH", clientA.csrfToken(), "{\"permission\":\"ADMIN\"}")).statusCode());
        assertEquals(400, send(clientA.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "PATCH", clientA.csrfToken(), "{\"permission\":\"\"}")).statusCode());
        assertEquals(400, send(clientA.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "PATCH", clientA.csrfToken(), "{}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "PATCH", clientB.csrfToken(), "{\"permission\":\"EDIT\"}")).statusCode());
        assertEquals(404, send(clientC.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "PATCH", clientC.csrfToken(), "{\"permission\":\"EDIT\"}")).statusCode());

        // 4. A upgrades B to EDIT.
        HttpResponse<String> upgraded = send(clientA.client(), request(
                "/api/files/" + file.id() + "/shares/" + shareId, "PATCH", clientA.csrfToken(),
                "{\"permission\":\"EDIT\"}"));
        assertEquals(200, upgraded.statusCode());
        assertTrue(upgraded.body().contains("\"permission\":\"EDIT\""));
        assertTrue(fileAccessService.canCreateVersion(bob.id(), file.id()));
        assertTrue(fileAccessService.canRestoreVersion(bob.id(), file.id()));
        assertFalse(fileAccessService.canManageSharing(bob.id(), file.id()));
        assertEquals(SharePermission.EDIT, fileSharingService.listFilesSharedWithMe(bob.id()).get(0).permission());

        // 5. B uploads Version 2 -> accepted and attributed to B; owner remains A.
        HttpResponse<String> v2Http = clientB.client().send(multipartVersionRequest(
                "/api/files/" + file.id() + "/versions", FileVersionService.etag(file.id(), 1),
                clientB.csrfToken(), v2Bytes), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, v2Http.statusCode());
        assertTrue(v2Http.body().contains("\"versionNumber\":2"));
        assertTrue(v2Http.body().contains("\"uploaderUserId\":\"" + bob.id() + "\""));
        assertEquals(alice.id(), jdbc.queryForObject(
                "SELECT owner_id FROM files WHERE id = ?", UUID.class, file.id()));
        assertEquals(bob.id(), jdbc.queryForObject(
                "SELECT uploader_user_id FROM file_versions WHERE file_id = ? AND version_number = 2",
                UUID.class, file.id()));

        // EDIT recipient B STILL cannot rename, move, delete, re-share, update permissions, or revoke.
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id(),
                "PATCH", clientB.csrfToken(), "{\"name\":\"stolen.txt\"}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id(),
                "PATCH", clientB.csrfToken(), "{\"folderId\":null}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id(),
                "DELETE", clientB.csrfToken(), null)).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id() + "/shares",
                "POST", clientB.csrfToken(), "{\"email\":\"" + carol.email() + "\",\"permission\":\"VIEW\"}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "PATCH", clientB.csrfToken(), "{\"permission\":\"VIEW\"}")).statusCode());
        assertEquals(403, send(clientB.client(), request("/api/files/" + file.id() + "/shares/" + shareId,
                "DELETE", clientB.csrfToken(), null)).statusCode());

        // 6. A uploads Version 3 -> attributed to A.
        HttpResponse<String> v3Http = clientA.client().send(multipartVersionRequest(
                "/api/files/" + file.id() + "/versions", FileVersionService.etag(file.id(), 2),
                clientA.csrfToken(), v3Bytes), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, v3Http.statusCode());
        assertTrue(v3Http.body().contains("\"versionNumber\":3"));
        assertTrue(v3Http.body().contains("\"uploaderUserId\":\"" + alice.id() + "\""));

        // 7. B restores Version 1 -> Version 4, attributed to B, immutable history preserved.
        HttpResponse<String> v4Http = send(clientB.client(), restoreRequest(file.id(), 1, 3, clientB.csrfToken()));
        assertEquals(201, v4Http.statusCode());
        assertTrue(v4Http.body().contains("\"versionNumber\":4"));
        assertTrue(v4Http.body().contains("\"uploaderUserId\":\"" + bob.id() + "\""));

        FileVersionHistoryResponse history = fileVersionService.list(file.id(), alice.id());
        assertEquals(4, history.currentVersionNumber());
        assertEquals(4, history.versions().size());
        assertEquals(alice.id(), history.versions().get(0).uploaderUserId());
        assertEquals(bob.id(), history.versions().get(1).uploaderUserId());
        assertEquals(alice.id(), history.versions().get(2).uploaderUserId());
        assertEquals(bob.id(), history.versions().get(3).uploaderUserId());
        assertEquals(sha256(v1Bytes), sha256(downloadVersion(file.id(), 1, alice.id())));
        assertEquals(sha256(v2Bytes), sha256(downloadVersion(file.id(), 2, alice.id())));
        assertEquals(sha256(v3Bytes), sha256(downloadVersion(file.id(), 3, alice.id())));
        assertEquals(sha256(v1Bytes), sha256(downloadVersion(file.id(), 4, alice.id())));
        assertEquals(sha256(v1Bytes), sha256(download(file.id(), alice.id())));
        assertEquals(4, storageService.listStoredKeys().size());

        // Historical authorship in PostgreSQL is immutable.
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "UPDATE file_versions SET uploader_user_id = ? WHERE file_id = ? AND version_number = 2",
                alice.id(), file.id()));

        // 8. A downgrades B back to VIEW -> B cannot modify or restore anymore, can still read.
        HttpResponse<String> downgraded = send(clientA.client(), request(
                "/api/files/" + file.id() + "/shares/" + shareId, "PATCH", clientA.csrfToken(),
                "{\"permission\":\"VIEW\"}"));
        assertEquals(200, downgraded.statusCode());
        assertTrue(downgraded.body().contains("\"permission\":\"VIEW\""));
        assertEquals(403, clientB.client().send(multipartVersionRequest("/api/files/" + file.id() + "/versions",
                FileVersionService.etag(file.id(), 4), clientB.csrfToken(), new byte[] {5}),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(403, send(clientB.client(), restoreRequest(file.id(), 2, 4, clientB.csrfToken())).statusCode());
        assertEquals(200, sendBytes(clientB.client(), "/api/files/" + file.id() + "/download").statusCode());

        // 9. A revokes B's access -> B cannot download or read.
        assertEquals(204, send(clientA.client(), request(
                "/api/files/" + file.id() + "/shares/" + shareId, "DELETE", clientA.csrfToken(), null)).statusCode());
        assertEquals(404, sendBytes(clientB.client(), "/api/files/" + file.id() + "/download").statusCode());
        assertEquals(404, send(clientB.client(), request("/api/files/" + file.id() + "/versions", "GET", null, null)).statusCode());

        // 10. Unrelated User C remained unauthorized throughout.
        assertEquals(404, send(clientC.client(), request("/api/files/" + file.id(), "GET", null, null)).statusCode());
        assertEquals(404, clientC.client().send(multipartVersionRequest("/api/files/" + file.id() + "/versions",
                FileVersionService.etag(file.id(), 4), clientC.csrfToken(), new byte[] {7}),
                HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(404, send(clientC.client(), restoreRequest(file.id(), 1, 4, clientC.csrfToken())).statusCode());
    }

    @Test
    void concurrentCollaborativeEditsAndRevocationOrDowngradeOrDeletionRacesPreserveIntegrity() throws Exception {
        UserAccount alice = register("race-owner@example.com");
        UserAccount bob = register("race-editor@example.com");
        byte[] v1 = "initial-race-bytes".getBytes(StandardCharsets.UTF_8);

        // Scenario A: Concurrent edits on the same base version by Owner A and Editor B.
        FileResponse fileA = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "race-a.bin", "application/octet-stream", v1));
        FileShareResponse shareA = fileSharingService.shareFile(fileA.id(), bob.email(), SharePermission.EDIT, alice.id());
        assertEquals(SharePermission.EDIT, shareA.permission());

        BlockingMultipartFile slowEditorUpload = new BlockingMultipartFile("bob-v2-bytes".getBytes(StandardCharsets.UTF_8));
        String baseEtagA = FileVersionService.etag(fileA.id(), 1);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<FileVersionResponse> editorTask = pool.submit(() ->
                    fileVersionService.upload(fileA.id(), bob.id(), baseEtagA, slowEditorUpload, "bob edit"));
            assertTrue(slowEditorUpload.readStarted.await(5, TimeUnit.SECONDS));

            // Competing upload on same base ETag while first is in-flight -> 409 revision_in_progress.
            ApiException conflict = assertThrows(ApiException.class, () -> fileVersionService.upload(
                    fileA.id(), alice.id(), baseEtagA,
                    new MockMultipartFile("file", "race-a.bin", "application/octet-stream", new byte[] {9, 9}),
                    "alice competing edit"));
            assertEquals(409, conflict.status().value());

            slowEditorUpload.releaseRead.countDown();
            FileVersionResponse committed = editorTask.get(10, TimeUnit.SECONDS);
            assertEquals(2, committed.versionNumber());
            assertEquals(bob.id(), committed.uploaderUserId());
        }
        // Stale ETag after v2 committed -> 412 stale_file_version (no silent overwrite).
        ApiException stale = assertThrows(ApiException.class, () -> fileVersionService.upload(
                fileA.id(), alice.id(), baseEtagA,
                new MockMultipartFile("file", "race-a.bin", "application/octet-stream", new byte[] {8, 8}),
                "stale edit"));
        assertEquals(412, stale.status().value());

        // Scenario B: Owner downgrades EDIT -> VIEW while Editor B is streaming an upload.
        FileResponse fileB = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "race-b.bin", "application/octet-stream", v1));
        FileShareResponse shareB = fileSharingService.shareFile(fileB.id(), bob.email(), SharePermission.EDIT, alice.id());
        int keysBeforeDowngradeRace = storageService.listStoredKeys().size();
        BlockingMultipartFile slowDowngradeUpload = new BlockingMultipartFile("should-not-commit-downgrade".getBytes(StandardCharsets.UTF_8));
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> editorStatus = pool.submit(() -> statusOf(() -> fileVersionService.upload(
                    fileB.id(), bob.id(), FileVersionService.etag(fileB.id(), 1), slowDowngradeUpload, "late edit")));
            assertTrue(slowDowngradeUpload.readStarted.await(5, TimeUnit.SECONDS));

            fileSharingService.updateSharePermission(fileB.id(), shareB.id(), SharePermission.VIEW, alice.id());
            slowDowngradeUpload.releaseRead.countDown();

            assertEquals(403, editorStatus.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, fileVersionService.list(fileB.id(), alice.id()).currentVersionNumber());
        assertEquals(keysBeforeDowngradeRace, storageService.listStoredKeys().size());
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM file_versions WHERE file_id = ? AND status = 'pending'",
                Long.class, fileB.id()));

        // Scenario C: Owner revokes share while Editor B is streaming an upload.
        FileResponse fileC = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "race-c.bin", "application/octet-stream", v1));
        FileShareResponse shareC = fileSharingService.shareFile(fileC.id(), bob.email(), SharePermission.EDIT, alice.id());
        int keysBeforeRevokeRace = storageService.listStoredKeys().size();
        BlockingMultipartFile slowRevokeUpload = new BlockingMultipartFile("should-not-commit-revoke".getBytes(StandardCharsets.UTF_8));
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> editorStatus = pool.submit(() -> statusOf(() -> fileVersionService.upload(
                    fileC.id(), bob.id(), FileVersionService.etag(fileC.id(), 1), slowRevokeUpload, "late edit")));
            assertTrue(slowRevokeUpload.readStarted.await(5, TimeUnit.SECONDS));

            fileSharingService.revokeShare(fileC.id(), shareC.id(), alice.id());
            slowRevokeUpload.releaseRead.countDown();

            assertEquals(404, editorStatus.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, fileVersionService.list(fileC.id(), alice.id()).currentVersionNumber());
        assertEquals(keysBeforeRevokeRace, storageService.listStoredKeys().size());

        // Scenario D: Owner deletes file while Editor B is streaming an upload -> rejected & staged bytes cleaned up.
        FileResponse fileD = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "race-d.bin", "application/octet-stream", v1));
        fileSharingService.shareFile(fileD.id(), bob.email(), SharePermission.EDIT, alice.id());
        int keysBeforeDeleteRace = storageService.listStoredKeys().size();
        BlockingMultipartFile slowDeleteUpload = new BlockingMultipartFile("should-not-commit-delete".getBytes(StandardCharsets.UTF_8));
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> editorStatus = pool.submit(() -> statusOf(() -> fileVersionService.upload(
                    fileD.id(), bob.id(), FileVersionService.etag(fileD.id(), 1), slowDeleteUpload, "edit vs delete")));
            assertTrue(slowDeleteUpload.readStarted.await(5, TimeUnit.SECONDS));

            fileService.delete(fileD.id(), alice.id());
            slowDeleteUpload.releaseRead.countDown();

            assertEquals(404, editorStatus.get(10, TimeUnit.SECONDS));
        }
        assertEquals(keysBeforeDeleteRace - 1, storageService.listStoredKeys().size());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM file_shares WHERE file_id = ?", Long.class, fileD.id()));
    }

    @Test
    void editPermissionsAuthorshipAndPasswordChangeSurviveRestartAndRevokeOldSessions() throws Exception {
        UserAccount alice = register("persist-owner@example.com");
        UserAccount bob = register("persist-editor@example.com");
        byte[] v1 = "persist-v1".getBytes(StandardCharsets.UTF_8);
        byte[] v2 = "persist-v2-by-bob".getBytes(StandardCharsets.UTF_8);

        FileResponse file = fileService.upload(alice.id(), null,
                new MockMultipartFile("file", "notes.txt", "text/plain", v1));
        FileShareResponse share = fileSharingService.shareFile(file.id(), bob.email(), SharePermission.EDIT, alice.id());
        assertEquals(SharePermission.EDIT, share.permission());

        FileVersionResponse v2Resp = fileVersionService.upload(file.id(), bob.id(),
                FileVersionService.etag(file.id(), 1),
                new MockMultipartFile("file", "notes.txt", "text/plain", v2), "editor revision");
        assertEquals(bob.id(), v2Resp.uploaderUserId());

        // Password change invalidates old session while preserving EDIT sharing & historical authorship.
        AuthenticatedHttpClient oldSessionB = loginClient(bob.email());
        String newPassword = "a brand new sufficiently long password";
        userProfileService.changePassword(principal(bob), new ChangePasswordRequest(
                PASSWORD, new ResetPasswordRequest(newPassword, newPassword)));
        assertEquals(401, send(oldSessionB.client(), request("/api/files/shared-with-me", "GET", null, null)).statusCode());

        // Restart Spring application context against same PostgreSQL DB & storage root.
        try (ConfigurableApplicationContext restarted = new SpringApplication(CloudStorageApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--app.storage.root=" + STORAGE_ROOT,
                "--app.cors.allowed-origins=http://localhost:3000")) {
            FileSharingService restartedSharing = restarted.getBean(FileSharingService.class);
            FileVersionService restartedVersions = restarted.getBean(FileVersionService.class);

            List<SharedFileResponse> shared = restartedSharing.listFilesSharedWithMe(bob.id());
            assertEquals(1, shared.size());
            assertEquals(SharePermission.EDIT, shared.get(0).permission());
            assertEquals(2, shared.get(0).currentVersionNumber());

            FileVersionHistoryResponse history = restartedVersions.list(file.id(), bob.id());
            assertEquals(2, history.versions().size());
            assertEquals(alice.id(), history.versions().get(0).uploaderUserId());
            assertEquals(bob.id(), history.versions().get(1).uploaderUserId());
            assertEquals(sha256(v2), history.versions().get(1).sha256());
        }
    }

    private HttpRequest restoreRequest(UUID fileId, int sourceVersion, int expectedVersion, String csrfToken) {
        return HttpRequest.newBuilder(URI.create(baseUrl() + "/api/files/" + fileId
                        + "/versions/" + sourceVersion + "/restore"))
                .header("X-CSRF-TOKEN", csrfToken)
                .header("If-Match", FileVersionService.etag(fileId, expectedVersion))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"changeMessage\":\"restore v" + sourceVersion + "\"}"))
                .build();
    }

    private UserAccount register(String email) {
        return authService.register(email, PASSWORD);
    }

    private UserPrincipal principal(UserAccount account) {
        return new UserPrincipal(account.id(), account.email(), account.passwordHash(),
                userRepository.findCredentialVersion(account.id()).orElse(0L));
    }

    private byte[] download(UUID fileId, UUID userId) throws IOException {
        FileService.DownloadFile download = fileService.openDownload(fileId, userId);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        fileService.writeDownload(download, output);
        return output.toByteArray();
    }

    private byte[] downloadVersion(UUID fileId, int versionNumber, UUID userId) throws IOException {
        FileVersionService.VersionDownload download = fileVersionService.openDownload(fileId, versionNumber, userId);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        fileVersionService.writeDownload(download, output);
        return output.toByteArray();
    }

    @Test
    void mvcSharingRendersAndManagesExistingGrantsWithCsrfAndNoCrossFileAccess() throws Exception {
        UserAccount owner = register("mvc-owner@example.test");
        UserAccount viewer = register("mvc-viewer@example.test");
        UserAccount editor = register("mvc-editor@example.test");
        UserAccount unrelated = register("mvc-unrelated@example.test");
        userProfileService.updateDisplayName(principal(viewer), new UpdateProfileRequest("<img src=x onerror=alert(1)>"));
        var ownerHttp = loginClient(owner.email());
        var viewerHttp = loginClient(viewer.email());
        var editorHttp = loginClient(editor.email());
        var unrelatedHttp = loginClient(unrelated.email());
        var file = fileService.upload(owner.id(), null, new MockMultipartFile("file", "shared.txt", "text/plain", new byte[] {1}));
        var second = fileService.upload(owner.id(), null, new MockMultipartFile("file", "other.txt", "text/plain", new byte[] {2}));
        var keys = storageService.listStoredKeys();
        String sharing = "/files/" + file.id() + "/sharing";
        String grantForm = "email=mvc-viewer%40example.test";
        assertEquals(403, form(ownerHttp, sharing, grantForm, false).statusCode());
        assertEquals(400, form(ownerHttp, sharing, "email=invalid&permission=EDIT", true).statusCode());
        assertEquals(400, form(ownerHttp, sharing, grantForm + "&permission=OWNER", true).statusCode());
        assertEquals(400, form(ownerHttp, sharing, "email=mvc-owner%40example.test", true).statusCode());
        assertEquals(404, form(ownerHttp, sharing, "email=missing%40example.test", true).statusCode());
        var grant = form(ownerHttp, sharing, grantForm + "&returnUrl=https://example.test", true);
        assertEquals(302, grant.statusCode());
        assertEquals(URI.create(baseUrl() + sharing),
                URI.create(baseUrl()).resolve(grant.headers().firstValue("Location").orElseThrow()));
        assertEquals(409, form(ownerHttp, sharing, grantForm, true).statusCode());

        var viewGrant = fileSharingService.listFileShares(file.id(), owner.id()).getFirst();
        assertEquals(SharePermission.VIEW, viewGrant.permission());
        fileSharingService.shareFile(file.id(), editor.email(), SharePermission.EDIT, owner.id());
        var otherGrant = fileSharingService.shareFile(second.id(), viewer.email(), owner.id());
        var sharesApi = getSharingPage(ownerHttp, "/api/files/" + file.id() + "/shares");
        assertEquals(200, sharesApi.statusCode());
        assertTrue(sharesApi.body().contains(viewGrant.id().toString()));

        var screen = getSharingPage(ownerHttp, sharing + "?lang=en");
        assertEquals(200, screen.statusCode(), screen.body());
        assertEquals("private, no-store", screen.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(screen.body().contains("People with access"));
        assertTrue(screen.body().contains("mvc-editor@example.test"));
        assertTrue(screen.body().contains("&lt;img src=x onerror=alert(1)&gt;"));
        assertFalse(screen.body().contains("<img src=x"));
        assertTrue(screen.body().contains("name=\"_csrf\""));
        assertTrue(getSharingPage(ownerHttp, "/shared-by-me?lang=en").body().contains("Recipients: 2"));
        assertTrue(getSharingPage(viewerHttp, "/shared-with-me?lang=pt-BR").body().contains("Leitor"));
        assertTrue(getSharingPage(editorHttp, "/shared-with-me?lang=en").body().contains("Editor"));
        assertFalse(getSharingPage(editorHttp, "/shared-with-me").body().contains(sharing));
        assertFalse(getSharingPage(unrelatedHttp, "/shared-with-me?lang=en").body().contains("shared.txt"));
        assertEquals(403, getSharingPage(editorHttp, sharing).statusCode());
        assertEquals(404, getSharingPage(unrelatedHttp, sharing).statusCode());

        String item = sharing + "/" + viewGrant.id();
        assertEquals(404, form(ownerHttp, sharing + "/" + otherGrant.id() + "/permission", "permission=EDIT", true).statusCode());
        assertEquals(404, getSharingPage(ownerHttp, sharing + "/" + otherGrant.id() + "/revoke").statusCode());
        assertEquals(403, form(editorHttp, item + "/permission", "permission=EDIT", true).statusCode());
        assertEquals(403, form(viewerHttp, item + "/revoke", "", true).statusCode());
        assertEquals(403, form(editorHttp, sharing, "email=mvc-unrelated%40example.test", true).statusCode());
        assertEquals(302, form(ownerHttp, item + "/permission", "permission=EDIT", true).statusCode());
        assertEquals(SharePermission.EDIT, fileSharingService.listFileShares(file.id(), owner.id()).stream()
                .filter(entry -> entry.id().equals(viewGrant.id())).findFirst().orElseThrow().permission());
        assertEquals(302, form(ownerHttp, item + "/permission", "permission=VIEW", true).statusCode());
        assertEquals(200, getSharingPage(ownerHttp, item + "/revoke").statusCode());
        assertTrue(getSharingPage(viewerHttp, "/shared-with-me").body().contains("shared.txt"));
        assertEquals(302, form(ownerHttp, item + "/revoke", "", true).statusCode());
        assertEquals(404, getSharingPage(ownerHttp, item + "/revoke").statusCode());
        assertEquals(404, getSharingPage(viewerHttp, "/files/" + file.id() + "/versions").statusCode());
        assertFalse(getSharingPage(viewerHttp, "/shared-with-me").body().contains("shared.txt"));
        assertTrue(getSharingPage(editorHttp, "/shared-with-me").body().contains("shared.txt"));
        assertEquals(keys, storageService.listStoredKeys());
        fileService.delete(file.id(), owner.id());
        assertEquals(404, getSharingPage(ownerHttp, sharing).statusCode());
        assertFalse(getSharingPage(editorHttp, "/shared-with-me").body().contains("shared.txt"));
    }

    @Test
    void simultaneousPermissionChangesAndRestoresPreserveGrantAndRevisionIdentity() throws Exception {
        var owner = register("restore-owner@example.test");
        var firstEditor = register("restore-first@example.test");
        var secondEditor = register("restore-second@example.test");
        byte[] original = "original revision".getBytes(StandardCharsets.UTF_8);
        var file = fileService.upload(owner.id(), null, new MockMultipartFile("file", "draft.txt", "text/plain", original));
        var firstGrant = fileSharingService.shareFile(file.id(), firstEditor.email(), SharePermission.EDIT, owner.id());
        fileSharingService.shareFile(file.id(), secondEditor.email(), SharePermission.EDIT, owner.id());
        try (var workers = Executors.newFixedThreadPool(2)) {
            var view = workers.submit(() -> fileSharingService.updateSharePermission(
                    file.id(), firstGrant.id(), SharePermission.VIEW, owner.id()));
            var edit = workers.submit(() -> fileSharingService.updateSharePermission(
                    file.id(), firstGrant.id(), SharePermission.EDIT, owner.id()));
            assertEquals(firstGrant.id(), view.get(10, TimeUnit.SECONDS).id());
            assertEquals(firstGrant.id(), edit.get(10, TimeUnit.SECONDS).id());
            assertEquals(2, fileSharingService.listFileShares(file.id(), owner.id()).size());
            fileSharingService.updateSharePermission(file.id(), firstGrant.id(), SharePermission.EDIT, owner.id());

            String etag = FileVersionService.etag(file.id(), 1);
            var start = new CountDownLatch(1);
            var a = workers.submit(() -> {
                start.await();
                return statusOf(() -> fileVersionService.restore(file.id(), 1, firstEditor.id(), etag, null));
            });
            var b = workers.submit(() -> {
                start.await();
                return statusOf(() -> fileVersionService.restore(file.id(), 1, secondEditor.id(), etag, null));
            });
            start.countDown();
            int aStatus = a.get(10, TimeUnit.SECONDS);
            int bStatus = b.get(10, TimeUnit.SECONDS);
            assertTrue((aStatus == 200 && (bStatus == 409 || bStatus == 412))
                    || (bStatus == 200 && (aStatus == 409 || aStatus == 412)));
            var history = fileVersionService.list(file.id(), owner.id());
            assertEquals(2, history.currentVersionNumber());
            assertEquals(2, history.versions().size());
            assertEquals(aStatus == 200 ? firstEditor.id() : secondEditor.id(), history.versions().getLast().uploaderUserId());
            assertArrayEquals(original, downloadVersion(file.id(), 1, owner.id()));
            assertArrayEquals(original, downloadVersion(file.id(), 2, owner.id()));
            assertEquals(2, storageService.listStoredKeys().size());
        }
    }

    @Test
    void sharedWorkspacesPageByAuthenticatedOwnerAndRecipient() throws Exception {
        var owner = register("page-owner@example.test");
        var recipient = register("page-recipient@example.test");
        var other = register("page-other@example.test");
        for (int index = 1; index <= 21; index++) {
            String name = "fixture-" + index + ".txt";
            var file = fileService.upload(owner.id(), null,
                    new MockMultipartFile("file", name, "text/plain", new byte[] {1}));
            fileSharingService.shareFile(file.id(), recipient.email(), owner.id());
        }
        fileService.upload(owner.id(), null,
                new MockMultipartFile("file", "private.txt", "text/plain", new byte[] {1}));
        var ownerHttp = loginClient(owner.email());
        var recipientHttp = loginClient(recipient.email());
        var otherHttp = loginClient(other.email());
        for (String route : List.of("/shared-by-me", "/shared-with-me")) {
            var client = route.endsWith("by-me") ? ownerHttp : recipientHttp;
            var first = getSharingPage(client, route + "?lang=en");
            assertEquals(200, first.statusCode(), first.body());
            assertTrue(first.body().contains("Page 1 of 2"));
            assertTrue(first.body().contains("fixture-21.txt"));
            assertFalse(first.body().contains("fixture-1.txt"));
            assertFalse(first.body().contains("private.txt"));
            var last = getSharingPage(client, route + "?page=999");
            assertEquals(200, last.statusCode(), last.body());
            assertTrue(last.body().contains("Page 2 of 2"));
            assertTrue(last.body().contains("fixture-1.txt"));
            assertFalse(last.body().contains("fixture-21.txt"));
            assertFalse(getSharingPage(otherHttp, route).body().contains("fixture-1.txt"));
        }
    }

    @Test
    void task14CompetingUploadAndRestorePreserveHistoryAcrossFiveOrderings() throws Exception {
        var owner = register("task14-owner@example.test");
        var first = register("task14-editor1@example.test");
        var second = register("task14-editor2@example.test");
        byte[] initial = {10, 11, 12};
        byte[] revised = {20, 21, 22};
        try (var worker = Executors.newSingleThreadExecutor()) {
            for (int round = 0; round < 5; round++) {
                var file = fileService.upload(owner.id(), null,
                        new MockMultipartFile("file", "audit.txt", "text/plain", initial));
                fileSharingService.shareFile(file.id(), first.email(), SharePermission.EDIT, owner.id());
                fileSharingService.shareFile(file.id(), second.email(), SharePermission.EDIT, owner.id());
                var before = storageService.listStoredKeys();
                var slow = new BlockingMultipartFile(revised);
                String etag = FileVersionService.etag(file.id(), 1);
                var upload = worker.submit(() -> fileVersionService.upload(file.id(), first.id(), etag, slow, null));
                try {
                    assertTrue(slow.readStarted.await(5, TimeUnit.SECONDS));
                    assertEquals(409, statusOf(() -> fileVersionService.restore(file.id(), 1, second.id(), etag, null)));
                } finally {
                    slow.releaseRead.countDown();
                }
                assertEquals(first.id(), upload.get(10, TimeUnit.SECONDS).uploaderUserId());
                assertEquals(412, statusOf(() -> fileVersionService.restore(file.id(), 1, second.id(), etag, null)));
                var history = fileVersionService.list(file.id(), owner.id());
                assertEquals(2, history.currentVersionNumber());
                assertEquals(2, history.versions().size());
                assertArrayEquals(initial, downloadVersion(file.id(), 1, owner.id()));
                assertArrayEquals(revised, downloadVersion(file.id(), 2, owner.id()));
                assertTrue(storageService.listStoredKeys().containsAll(before));
                assertEquals(before.size() + 1, storageService.listStoredKeys().size());
            }
        }
    }

    @Test
    void task14OpposingFolderMovesCannotPersistCycleAcrossTenRaces() throws Exception {
        var owner = register("task14-folder-owner@example.test");
        try (var workers = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 10; round++) {
                var a = folderService.create(owner.id(), null, "Alpha");
                var b = folderService.create(owner.id(), null, "Beta");
                var start = new CountDownLatch(1);
                var moveA = workers.submit(() -> {
                    start.await();
                    return statusOf(() -> folderService.patch(a.id(), owner.id(), false, null, true, b.id()));
                });
                var moveB = workers.submit(() -> {
                    start.await();
                    return statusOf(() -> folderService.patch(b.id(), owner.id(), false, null, true, a.id()));
                });
                start.countDown();
                int aStatus = moveA.get(10, TimeUnit.SECONDS);
                int bStatus = moveB.get(10, TimeUnit.SECONDS);
                assertEquals(Set.of(200, 409), Set.of(aStatus, bStatus));
                var aParent = folderService.get(a.id(), owner.id()).parentId();
                var bParent = folderService.get(b.id(), owner.id()).parentId();
                assertTrue(aStatus == 200 ? b.id().equals(aParent) && bParent == null
                        : a.id().equals(bParent) && aParent == null);
            }
        }
        assertTrue(storageService.listStoredKeys().isEmpty());
    }

    private HttpResponse<String> getSharingPage(AuthenticatedHttpClient client, String path) throws Exception {
        return send(client.client(), request(path, "GET", null, null));
    }

    private HttpResponse<String> form(AuthenticatedHttpClient client, String path, String body, boolean includeCsrf)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Content-Type", "application/x-www-form-urlencoded");
        if (includeCsrf) {
            request.header("X-CSRF-TOKEN", client.csrfToken());
        }
        return send(client.client(), request.POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private AuthenticatedHttpClient loginClient(String email) throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String token = csrfToken(send(client, request("/api/auth/csrf", "GET", null, null)).body());
        HttpResponse<String> login = send(client, request("/api/auth/login", "POST", token,
                "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"));
        assertEquals(200, login.statusCode());
        String authenticatedToken = csrfToken(send(client, request("/api/auth/csrf", "GET", null, null)).body());
        return new AuthenticatedHttpClient(client, authenticatedToken);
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

    private HttpRequest multipartVersionRequest(String path, String etag, String csrfToken, byte[] fileContent) {
        String boundary = "CloudStorageShareBoundary" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try {
            body.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"revision.bin\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(fileContent);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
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

    private HttpResponse<String> send(HttpClient client, HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> sendBytes(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private String csrfToken(String body) {
        Matcher matcher = Pattern.compile("\\\"token\\\":\\\"([^\\\"]+)\\\"").matcher(body);
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private static int statusOf(Runnable action) {
        try {
            action.run();
            return 200;
        } catch (ApiException exception) {
            return exception.status().value();
        }
    }

    private String baseUrl() {
        int port = environment.getProperty("local.server.port", Integer.class);
        return "http://localhost:" + port;
    }

    private String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static Path createTemporaryStorageRoot() {
        try {
            return Files.createTempDirectory("cloud-storage-sharing-test-");
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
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
                                throw new IOException("Timed out waiting for competing operation");
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted while waiting for competing operation", exception);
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
