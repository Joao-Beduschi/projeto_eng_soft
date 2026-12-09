package com.cloudstorage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudstorage.exception.ApiException;
import com.cloudstorage.validation.NameValidator;
import org.junit.jupiter.api.Test;

class NameValidatorAuditTest {
    @Test
    void preservesUnicodeNamesAndTrimsWhitespace() {
        assertEquals("relatório.txt", NameValidator.validate("  relato\u0301rio.txt  ", "file"));
    }

    @Test
    void rejectsSeparatorsControlsAndExcessiveUtf8Length() {
        for (String name : new String[]{"parent/fixture.txt", "parent\\fixture.txt", "fixture\u0000.txt",
                "é".repeat(128)}) {
            assertEquals("invalid_file_name",
                    assertThrows(ApiException.class, () -> NameValidator.validate(name, "file")).code());
        }
    }
}
