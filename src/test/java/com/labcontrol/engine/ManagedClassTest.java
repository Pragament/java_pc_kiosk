package com.labcontrol.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import junit.framework.TestCase;

import java.util.HashSet;
import java.util.Set;

public class ManagedClassTest extends TestCase {

    private final Set<String> blocked = new HashSet<>();

    private String apply(String mode, String names, boolean windows) throws Exception {
        blocked.clear();
        return ManagedClass.applyRules(new ObjectMapper().readTree(
                "{\"mode\":\"" + mode + "\",\"blocked\":" + names + "}"), windows, blocked);
    }

    public void testNewClassAllowsAllAppsUntilTheTeacherBlocksOne() throws Exception {
        for (boolean windows : new boolean[] {true, false}) {
            assertEquals("APPLIED", apply("BLOCKLIST", "[]", windows));
            assertTrue(blocked.isEmpty());
            assertEquals("APPLIED", apply("BLOCKLIST", "[\"msedge.exe\"]", windows));
            assertEquals(Set.of("msedge.exe"), blocked);
            blocked.clear();
            assertEquals("APPLIED", ManagedClass.applyRules(new ObjectMapper().readTree("{\"blocked\":[]}"), windows, blocked));
            assertTrue("no setting counts as all allowed", blocked.isEmpty());
        }
    }

    public void testBlockListWithNamesOfBothSystems() throws Exception {
        String names = "[\"firefox.exe\",\"notepad.exe\",\"gedit\"]";
        assertEquals("APPLIED", apply("BLOCKLIST", names, false));
        assertEquals(Set.of("firefox.exe", "notepad.exe", "gedit"), blocked);
        assertEquals("APPLIED", apply("BLOCKLIST", names, true));
        assertEquals(Set.of("firefox.exe", "notepad.exe"), blocked);
    }

    public void testAllowListClosesWhatWasNotAllowed() throws Exception {
        assertEquals("APPLIED", apply("ALLOWLIST", "[\"gedit\"]", false));
        assertFalse(blocked.contains("gedit"));
        assertTrue(blocked.contains("firefox.exe"));
        assertTrue(blocked.contains("soffice.bin"));
        assertEquals("APPLIED", apply("ALLOWLIST", "[\"gedit\"]", true));
        assertFalse(blocked.contains("soffice.bin"));
        assertEquals(19, blocked.size());
    }

    public void testUnknownAppsStillFail() throws Exception {
        assertEquals("FAILED", apply("BLOCKLIST", "[\"game.exe\"]", true));
        assertEquals("FAILED", apply("BLOCKLIST", "[\"game\"]", false));
        assertTrue(blocked.isEmpty());
    }

    public void testVisualStudioCodeIsBlockedLikeOtherApps() throws Exception {
        for (boolean windows : new boolean[] {true, false}) {
            assertEquals("APPLIED", apply("BLOCKLIST", "[\"code.exe\"]", windows));
            assertEquals(Set.of("code.exe"), blocked);
            assertEquals("APPLIED", apply("ALLOWLIST", "[]", windows));
            assertTrue(blocked.contains("code.exe"));
            assertEquals("APPLIED", apply("ALLOWLIST", "[\"code.exe\"]", windows));
            assertFalse(blocked.contains("code.exe"));
        }
        assertEquals("code.exe", RunningApps.name("/usr/share/code/code", false));
        assertEquals("code.exe", RunningApps.name("C:\\Programs\\Microsoft VS Code\\Code.exe", true));
    }
}
