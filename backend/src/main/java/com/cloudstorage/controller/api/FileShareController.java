package com.cloudstorage.controller.api;

import com.cloudstorage.dto.FileShareRequests.CreateShareRequest;
import com.cloudstorage.dto.FileShareRequests.UpdateSharePermissionRequest;
import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.dto.SharedFileResponse;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.FileSharingService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/files")
public class FileShareController {
    private final FileSharingService sharing;

    @Autowired
    public FileShareController(FileSharingService sharing) {
        this.sharing = sharing;
    }

    @PostMapping(path = "/{fileId}/shares", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<FileShareResponse> share(@AuthenticationPrincipal UserPrincipal user,
                                                   @PathVariable UUID fileId,
                                                   @Valid @RequestBody CreateShareRequest request) {
        SharePermission permission = SharePermission.parseOrDefault(request.permission(), SharePermission.VIEW);
        FileShareResponse created = sharing.shareFile(fileId, request.email(), permission, user.id());
        return ResponseEntity.created(URI.create("/api/files/" + fileId + "/shares/" + created.id()))
                .body(created);
    }

    @GetMapping("/{fileId}/shares")
    public List<FileShareResponse> listShares(@AuthenticationPrincipal UserPrincipal user,
                                              @PathVariable UUID fileId) {
        return sharing.listFileShares(fileId, user.id());
    }

    @PatchMapping(path = "/{fileId}/shares/{shareId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public FileShareResponse updatePermission(@AuthenticationPrincipal UserPrincipal user,
                                              @PathVariable UUID fileId,
                                              @PathVariable UUID shareId,
                                              @RequestBody UpdateSharePermissionRequest request) {
        SharePermission permission = SharePermission.parseOrDefault(
                request == null ? null : request.permission(), null);
        return sharing.updateSharePermission(fileId, shareId, permission, user.id());
    }

    @DeleteMapping("/{fileId}/shares/{shareId}")
    public ResponseEntity<Void> revoke(@AuthenticationPrincipal UserPrincipal user,
                                       @PathVariable UUID fileId,
                                       @PathVariable UUID shareId) {
        sharing.revokeShare(fileId, shareId, user.id());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/shared-with-me")
    public List<SharedFileResponse> sharedWithMe(@AuthenticationPrincipal UserPrincipal user) {
        return sharing.listFilesSharedWithMe(user.id());
    }
}
