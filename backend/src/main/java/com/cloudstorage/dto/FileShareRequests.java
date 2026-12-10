package com.cloudstorage.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class FileShareRequests {
    private FileShareRequests() {
    }

    public record CreateShareRequest(
            @NotBlank(message = "{validation.email.required}")
            @Email(message = "{validation.email.invalid}")
            @Size(max = 320, message = "{validation.email.length}")
            String email,
            String permission) {
        public CreateShareRequest {
            email = email == null ? null : email.strip();
        }

        public CreateShareRequest(String email) {
            this(email, null);
        }
    }

    public record UpdateSharePermissionRequest(String permission) {
    }
}
