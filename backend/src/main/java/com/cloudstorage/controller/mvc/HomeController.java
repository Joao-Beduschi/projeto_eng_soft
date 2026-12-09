package com.cloudstorage.controller.mvc;

import com.cloudstorage.dto.AuthRequests.LoginRequest;
import com.cloudstorage.dto.AuthRequests.RegisterRequest;
import com.cloudstorage.dto.FolderContentsResponse;
import com.cloudstorage.dto.FolderResponse;
import com.cloudstorage.exception.ApiException;
import com.cloudstorage.security.UserPrincipal;
import com.cloudstorage.service.AuthService;
import com.cloudstorage.service.FileService;
import com.cloudstorage.service.FolderService;
import com.cloudstorage.service.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class HomeController {
    private final AuthService accounts;
    private final SessionService sessions;
    private final FolderService folders;
    private final FileService files;
    private final Validator validator;
    private final MessageSource messages;

    @Autowired
    public HomeController(AuthService accounts, SessionService sessions, FolderService folders,
                          FileService files, Validator validator, MessageSource messages) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.folders = folders;
        this.files = files;
        this.validator = validator;
        this.messages = messages;
    }

    @GetMapping("/")
    public String home(@AuthenticationPrincipal UserPrincipal user, Model model) {
        if (user != null) {
            return workspace(user, null, model);
        }
        model.addAttribute("registering", false);
        return "auth/login";
    }

    @GetMapping("/index.html")
    public String legacyHome() {
        return "redirect:/";
    }

    @GetMapping({"/login", "/register"})
    public String authentication(@AuthenticationPrincipal UserPrincipal user, HttpServletRequest request, Model model) {
        if (user != null) {
            return "redirect:/files";
        }
        boolean registering = request.getRequestURI().equals(request.getContextPath() + "/register");
        model.addAttribute("registering", registering);
        return registering ? "auth/register" : "auth/login";
    }

    @PostMapping({"/login", "/register"})
    public String authenticate(@RequestParam(defaultValue = "") String email,
                               @RequestParam(defaultValue = "") String password,
                               @RequestParam(defaultValue = "") String confirmation,
                               HttpServletRequest request, HttpServletResponse response,
                               Model model, RedirectAttributes redirect) {
        boolean registering = request.getRequestURI().equals(request.getContextPath() + "/register");
        email = email.strip();
        Object credentials = registering ? new RegisterRequest(email, password) : new LoginRequest(email, password);
        List<String> errors = validator.validate(credentials).stream()
                .map(ConstraintViolation::getMessage).distinct().sorted().toList();
        if (!errors.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return authError(model, registering, email, errors);
        }
        if (registering && !password.equals(confirmation)) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            String message = messages.getMessage("auth.register.password_mismatch", null, LocaleContextHolder.getLocale());
            return authError(model, true, email, List.of(message));
        }
        try {
            if (registering) {
                accounts.register(email, password);
            }
            sessions.login(email, password, request, response);
        } catch (ApiException exception) {
            response.setStatus(exception.status().value());
            String message = registering && "email_already_registered".equals(exception.code())
                    ? messages.getMessage("auth.register.unavailable", null, LocaleContextHolder.getLocale())
                    : exception.resolveMessage(messages);
            return authError(model, registering, email, List.of(message));
        }
        redirect.addFlashAttribute("notice", registering ? "success.account_created" : "success.signed_in");
        return "redirect:/files";
    }

    @PostMapping("/logout")
    public String logout(HttpServletRequest request, HttpServletResponse response,
                         Authentication authentication, RedirectAttributes redirect) {
        sessions.logout(request, response, authentication);
        redirect.addFlashAttribute("notice", "success.signed_out");
        return "redirect:/login";
    }

    @GetMapping({"/files", "/folders/{folderId}"})
    public String workspace(@AuthenticationPrincipal UserPrincipal user,
                            @PathVariable(required = false) UUID folderId, Model model) {
        UUID ownerId = user.id();
        FolderContentsResponse contents = folderId == null
                ? new FolderContentsResponse(null, folders.list(ownerId, null), files.list(ownerId, null))
                : folders.contents(folderId, ownerId);
        List<FolderResponse> breadcrumbs = new ArrayList<>();
        for (FolderResponse folder = contents.folder(); folder != null;
                folder = folder.parentId() == null ? null : folders.get(folder.parentId(), ownerId)) {
            breadcrumbs.add(folder);
        }
        Collections.reverse(breadcrumbs);

        model.addAttribute("currentUser", accounts.accountDetails(ownerId));
        model.addAttribute("currentFolder", contents.folder());
        model.addAttribute("breadcrumbs", breadcrumbs);
        model.addAttribute("folders", contents.folders());
        model.addAttribute("files", contents.files());
        model.addAttribute("itemCount", contents.folders().size() + contents.files().size());
        return "workspace/index";
    }

    private String authError(Model model, boolean registering, String email, List<String> errors) {
        model.addAttribute("registering", registering);
        model.addAttribute("email", email);
        model.addAttribute("formErrors", errors);
        return registering ? "auth/register" : "auth/login";
    }
}
