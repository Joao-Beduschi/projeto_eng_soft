package com.cloudstorage.dto;

import java.util.UUID;

public record SharedByMeFile(UUID id, String name, long recipientCount) {
}
