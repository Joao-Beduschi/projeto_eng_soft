package com.cloudstorage.controller.mvc;

import com.cloudstorage.dto.FileShareRequests.CreateShareRequest;
import com.cloudstorage.dto.FileShareResponse;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.model.SharePermission;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileService;
import com.cloudstorage.service.FileSharingService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Validator;
import java.util.List;
import java.util.UUID;
import org.springframework.context.MessageSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class FileSharingMvcController {
    private static final String MANAGEMENT = "workspace/file-sharing";
    private static final String SHARE_PATH = "/files/{fileId}/sharing";
    private static final int PAGE_SIZE = 20;

    private final FileSharingService sharing;
    private final FileService files;
    private final AuthService accounts;
    private final Validator validator;
    private final MessageSource messages;

    public FileSharingMvcController(FileSharingService sharing, FileService files, AuthService accounts,
                                    Validator validator, MessageSource messages) {
        this.sharing = sharing;
        this.files = files;
        this.accounts = accounts;
        this.validator = validator;
        this.messages = messages;
    }

    @GetMapping(SHARE_PATH)
    public String sharing(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID fileId,
                          HttpServletResponse response, Model model) {
        populate(user, fileId, response, model);
        return MANAGEMENT;
    }

    @PostMapping(SHARE_PATH)
    public String grant(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID fileId,
                        @RequestParam(required = false) String email, @RequestParam(required = false) String permission,
                        HttpServletResponse response, Model model, RedirectAttributes redirect) {
        var request = new CreateShareRequest(email, permission);
        var violations = validator.validate(request);
        if (!violations.isEmpty()) {
            populate(user, fileId, response, model);
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            model.addAttribute("formErrors", violations.stream().map(error -> error.getMessage()).distinct().toList());
            model.addAttribute("recipientEmail", request.email());
            model.addAttribute("selectedPermission", permission);
            return MANAGEMENT;
        }
        try {
            sharing.shareFile(fileId, request.email(), SharePermission.parseOrDefault(permission, SharePermission.VIEW), user.id());
        } catch (ApiException error) {
            model.addAttribute("recipientEmail", request.email());
            model.addAttribute("selectedPermission", permission);
            return formError(user, fileId, response, model, error);
        }
        return redirect(fileId, redirect, "sharing.granted");
    }

    @PostMapping(SHARE_PATH + "/{shareId}/permission")
    public String update(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID fileId, @PathVariable UUID shareId,
                         @RequestParam(required = false) String permission, HttpServletResponse response,
                         Model model, RedirectAttributes redirect) {
        try {
            sharing.updateSharePermission(fileId, shareId, SharePermission.parseOrDefault(permission, null), user.id());
        } catch (ApiException error) {
            return formError(user, fileId, response, model, error);
        }
        return redirect(fileId, redirect, "sharing.updated");
    }

    @GetMapping(SHARE_PATH + "/{shareId}/revoke")
    public String confirmRevoke(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID fileId,
                                @PathVariable UUID shareId, HttpServletResponse response, Model model) {
        List<FileShareResponse> recipients = populate(user, fileId, response, model);
        FileShareResponse recipient = recipients.stream().filter(entry -> entry.id().equals(shareId)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "file_share_not_found"));
        model.addAttribute("confirmation", recipient);
        return MANAGEMENT;
    }

    @PostMapping(SHARE_PATH + "/{shareId}/revoke")
    public String revoke(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID fileId, @PathVariable UUID shareId,
                         RedirectAttributes redirect) {
        sharing.revokeShare(fileId, shareId, user.id());
        return redirect(fileId, redirect, "sharing.revoked");
    }

    @GetMapping("/shared-with-me")
    public String received(@AuthenticationPrincipal UserPrincipal user, @RequestParam(defaultValue = "1") int page,
                           HttpServletResponse response, Model model) {
        return workspace(user, page, false, response, model);
    }

    @GetMapping("/shared-by-me")
    public String sent(@AuthenticationPrincipal UserPrincipal user, @RequestParam(defaultValue = "1") int page,
                       HttpServletResponse response, Model model) {
        return workspace(user, page, true, response, model);
    }

    private String workspace(UserPrincipal user, int requestedPage, boolean sent,
                             HttpServletResponse response, Model model) {
        privatePage(user, response, model);
        int number = Math.max(0, Math.max(1, requestedPage) - 1);
        Page<?> page = sharedFiles(user.id(), number, sent);
        if (number > 0 && number >= page.getTotalPages()) {
            page = sharedFiles(user.id(), Math.max(0, page.getTotalPages() - 1), sent);
        }
        model.addAttribute("page", page);
        model.addAttribute("sent", sent);
        return "workspace/shared-files";
    }

    private Page<?> sharedFiles(UUID userId, int page, boolean sent) {
        PageRequest request = PageRequest.of(page, PAGE_SIZE);
        return sent ? sharing.listFilesSharedByMe(userId, request) : sharing.listFilesSharedWithMe(userId, request);
    }

    private List<FileShareResponse> populate(UserPrincipal user, UUID fileId, HttpServletResponse response, Model model) {
        privatePage(user, response, model);
        var recipients = sharing.listFileShares(fileId, user.id());
        model.addAttribute("recipients", recipients);
        model.addAttribute("file", files.get(fileId, user.id()));
        return recipients;
    }

    private void privatePage(UserPrincipal user, HttpServletResponse response, Model model) {
        response.setHeader("Cache-Control", "private, no-store");
        model.addAttribute("currentUser", accounts.accountDetails(user.id()));
    }

    private String formError(UserPrincipal user, UUID fileId, HttpServletResponse response, Model model, ApiException error) {
        populate(user, fileId, response, model);
        if (error.status() == HttpStatus.FORBIDDEN
                || (error.status() == HttpStatus.NOT_FOUND && !"share_recipient_not_found".equals(error.code()))) {
            throw error;
        }
        response.setStatus(error.status().value());
        model.addAttribute("formErrors", List.of(error.resolveMessage(messages)));
        return MANAGEMENT;
    }

    private static String redirect(UUID fileId, RedirectAttributes redirect, String message) {
        redirect.addFlashAttribute("notice", message);
        return "redirect:/files/" + fileId + "/sharing";
    }
}
