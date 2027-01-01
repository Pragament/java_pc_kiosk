package com.labcontrol.service;

import junit.framework.TestCase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class KioskFolderTest extends TestCase {
    public void testReadsTheModeOfThisPc() throws Exception {
        Path file = Files.createTempFile("mode", ".properties");
        try {
            Files.writeString(file, "MODE=visible\r\n");
            assertFalse(KioskFolder.mode(file).silent());
            Files.writeString(file, "MODE=silent\r\nCLASS_CODE=1a2B3c4D\r\n");
            assertEquals(new KioskFolder.Mode(true, "1A2B3C4D"), KioskFolder.mode(file));
            for (String wrong : new String[] {"", "MODE=other", "MODE=silent", "MODE=silent\nCLASS_CODE=12", "MODE=\\u00"}) {
                Files.writeString(file, wrong);
                try {
                    KioskFolder.mode(file);
                    fail(wrong);
                } catch (IOException expected) {
                    // A mode that is not clear must not become the other one.
                }
            }
        } finally {
            Files.delete(file);
        }
        assertFalse(KioskFolder.mode(file).silent());
    }
}
