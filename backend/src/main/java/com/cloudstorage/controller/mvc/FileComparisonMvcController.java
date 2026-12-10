package com.cloudstorage.controller.mvc;

import com.cloudstorage.dto.FileComparisonPageView;
import com.cloudstorage.dto.FileComparisonPageView.SplitHunk;
import com.cloudstorage.dto.FileComparisonResult;
import com.cloudstorage.dto.VersionHistoryViewModel.VersionItem;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileComparisonService;
import com.cloudstorage.service.FileVersionService;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
public class FileComparisonMvcController {
    private static final String TEMPLATE = "workspace/version-comparison";

    private final FileVersionService versions;
    private final FileComparisonService comparisons;
    private final AuthService accounts;
    private final MessageSource messages;

    public FileComparisonMvcController(FileVersionService versions, FileComparisonService comparisons,
                                       AuthService accounts, MessageSource messages) {
        this.versions = versions;
        this.comparisons = comparisons;
        this.accounts = accounts;
        this.messages = messages;
    }

    @GetMapping("/files/{fileId}/versions/compare")
    public String compare(@AuthenticationPrincipal UserPrincipal user, @PathVariable UUID fileId,
                          @RequestParam(required = false) String base, @RequestParam(required = false) String target,
                          @RequestParam(defaultValue = "unified") String view,
                          HttpServletResponse response, Model model) {
        response.setHeader("Cache-Control", "private, no-store");
        FileComparisonPageView page = versions.getComparisonVersions(fileId, user.id());
        model.addAttribute("page", page);
        model.addAttribute("currentUser", accounts.accountDetails(user.id()));
        model.addAttribute("mode", "split".equals(view) ? "split" : "unified");
        model.addAttribute("submitted", false);
        try {
            VersionItem original;
            VersionItem modified;
            boolean submitted = base != null || target != null;
            if (submitted) {
                if (base == null || target == null || base.isBlank() || target.isBlank()) {
                    throw invalid("comparison_missing_versions");
                }
                original = select(page, parse(base));
                modified = select(page, parse(target));
            } else if (!page.versions().isEmpty()) {
                original = page.versions().get(Math.min(1, page.versions().size() - 1));
                modified = page.versions().getFirst();
            } else {
                original = null;
                modified = null;
            }
            model.addAttribute("baseVersion", original);
            model.addAttribute("targetVersion", modified);

            if (!"unified".equals(view) && !"split".equals(view)) {
                throw invalid("comparison_invalid_view");
            }
            if (submitted) {
                model.addAttribute("submitted", true);
                FileComparisonResult result = comparisons.compareVersions(user.id(), fileId, original.id(), modified.id());
                model.addAttribute("result", result);
                if ("split".equals(view)) {
                    model.addAttribute("splitHunks", result.hunks().stream().map(SplitHunk::from).toList());
                }
            }
        } catch (ApiException error) {
            if (error.status() == HttpStatus.NOT_FOUND || error.status() == HttpStatus.FORBIDDEN) {
                throw error;
            }
            response.setStatus(error.status().value());
            model.addAttribute("comparisonError", error.resolveMessage(messages));
        }
        return TEMPLATE;
    }

    private static VersionItem select(FileComparisonPageView page, UUID id) {
        return page.versions().stream().filter(version -> version.id().equals(id)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "file_version_not_found"));
    }

    private static UUID parse(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Use the same localized validation message for malformed identifiers.
        }
        throw invalid("comparison_invalid_version");
    }

    private static ApiException invalid(String code) {
        return new ApiException(HttpStatus.BAD_REQUEST, code);
    }
}
