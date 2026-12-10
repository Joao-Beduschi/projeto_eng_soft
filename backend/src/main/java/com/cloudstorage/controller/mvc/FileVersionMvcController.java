package com.cloudstorage.controller.mvc;

import com.cloudstorage.dto.VersionHistoryViewModel;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileVersionService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/files/{fileId}/versions")
public class FileVersionMvcController {
    private static final Logger log = LoggerFactory.getLogger(FileVersionMvcController.class);
    static final int DEFAULT_PAGE_SIZE = 20;

    private final FileVersionService versions;
    private final AuthService accounts;
    private final MessageSource messages;

    @Autowired
    public FileVersionMvcController(FileVersionService versions,
                                    AuthService accounts,
                                    MessageSource messages) {
        this.versions = versions;
        this.accounts = accounts;
        this.messages = messages;
    }

    @GetMapping
    public String history(@AuthenticationPrincipal UserPrincipal user,
                          @PathVariable UUID fileId,
                          @RequestParam(defaultValue = "1") int page,
                          HttpServletResponse response,
                          Model model) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        populateModel(model, user.id(), fileId, page);
        return "workspace/versions";
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public String uploadVersion(@AuthenticationPrincipal UserPrincipal user,
                                @PathVariable UUID fileId,
                                @RequestParam(name = "file", required = false) MultipartFile file,
                                @RequestParam(name = "expectedEtag", required = false) String expectedEtag,
                                @RequestParam(name = "changeMessage", required = false) String changeMessage,
                                HttpServletResponse response,
                                Model model,
                                RedirectAttributes redirect) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        if (file == null || file.getOriginalFilename() == null || file.getOriginalFilename().isBlank()) {
            return renderRecoverableError(user.id(), fileId,
                    new ApiException(HttpStatus.BAD_REQUEST, "file_required"), response, model);
        }
        try {
            versions.upload(fileId, user.id(), expectedEtag, file, changeMessage);
            redirect.addFlashAttribute("notice", "versions.upload.success");
            return "redirect:/files/" + fileId + "/versions";
        } catch (ApiException exception) {
            return handleActionException(user.id(), fileId, exception, response, model);
        }
    }

    @PostMapping("/{versionId}/restore")
    public String restoreVersion(@AuthenticationPrincipal UserPrincipal user,
                                 @PathVariable UUID fileId,
                                 @PathVariable UUID versionId,
                                 @RequestParam(name = "expectedEtag", required = false) String expectedEtag,
                                 @RequestParam(name = "changeMessage", required = false) String changeMessage,
                                 HttpServletResponse response,
                                 Model model,
                                 RedirectAttributes redirect) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        try {
            versions.restoreByVersionId(fileId, versionId, user.id(), expectedEtag, changeMessage);
            redirect.addFlashAttribute("notice", "versions.restore.success");
            return "redirect:/files/" + fileId + "/versions";
        } catch (ApiException exception) {
            return handleActionException(user.id(), fileId, exception, response, model);
        }
    }

    @GetMapping("/{versionId}/download")
    public ResponseEntity<StreamingResponseBody> downloadVersion(@AuthenticationPrincipal UserPrincipal user,
                                                                 @PathVariable UUID fileId,
                                                                 @PathVariable UUID versionId) {
        FileVersionService.VersionDownload download = versions.openDownloadByVersionId(fileId, versionId, user.id());
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(download.fileName(), StandardCharsets.UTF_8)
                .build();
        StreamingResponseBody body = output -> {
            try {
                versions.writeDownload(download, output);
            } catch (IOException exception) {
                log.warn("Version download stream interrupted for file {} version id {}", fileId, versionId, exception);
                throw exception;
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(download.metadata().sizeBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(body);
    }

    private String handleActionException(UUID userId, UUID fileId, ApiException exception,
                                         HttpServletResponse response, Model model) {
        if (exception.status() == HttpStatus.FORBIDDEN || exception.status() == HttpStatus.NOT_FOUND) {
            throw exception;
        }
        return renderRecoverableError(userId, fileId, exception, response, model);
    }

    private String renderRecoverableError(UUID userId, UUID fileId, ApiException exception,
                                          HttpServletResponse response, Model model) {
        populateModel(model, userId, fileId, 1);
        response.setStatus(exception.status().value());
        model.addAttribute("formErrors", List.of(exception.resolveMessage(messages)));
        return "workspace/versions";
    }

    private void populateModel(Model model, UUID userId, UUID fileId, int page) {
        VersionHistoryViewModel history = versions.getVersionHistoryView(fileId, userId, page, DEFAULT_PAGE_SIZE);
        model.addAttribute("currentUser", accounts.accountDetails(userId));
        model.addAttribute("history", history);
    }
}
