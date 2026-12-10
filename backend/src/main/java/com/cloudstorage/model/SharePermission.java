package com.cloudstorage.model;

import com.cloudstorage.exception.ApiException;
import org.springframework.http.HttpStatus;

public enum SharePermission {
    VIEW,
    EDIT;

    public static SharePermission parseOrDefault(String raw, SharePermission defaultIfNull) {
        if (raw == null) {
            if (defaultIfNull != null) {
                return defaultIfNull;
            }
            throw invalid();
        }
        String normalized = raw.strip();
        for (SharePermission value : values()) {
            if (value.name().equals(normalized)) {
                return value;
            }
        }
        throw invalid();
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid_share_permission");
    }
}
