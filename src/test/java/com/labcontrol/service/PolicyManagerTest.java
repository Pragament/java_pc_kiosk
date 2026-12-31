package com.labcontrol.service;

import com.labcontrol.model.Policy;
import junit.framework.TestCase;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class PolicyManagerTest extends TestCase {

    private Path folder;
    private Path file;

    @Override
    protected void setUp() throws Exception {
        folder = Files.createTempDirectory("kiosk-policy");
        file = folder.resolve("policy.json");
    }

    @Override
    protected void tearDown() throws Exception {
        Files.deleteIfExists(file);
        Files.deleteIfExists(folder);
    }

    private Policy load(String json) throws Exception {
        Files.writeString(file, json);
        return new PolicyManager(file.toFile()).load();
    }

    public void testBlocksOnlyWhatTheFileLists() throws Exception {
        assertEquals(List.of(), load("{\"mode\":\"LOCKED\",\"blockedApps\":[],\"blockedSites\":[]}").blockedApps);
        assertEquals(List.of("notepad.exe"),
                load("{\"mode\":\"LOCKED\",\"blockedApps\":[\"notepad.exe\"],\"blockedSites\":[]}").blockedApps);
    }

    public void testANewFileBlocksNothingAndKeepsWhatIsAdded() {
        PolicyManager manager = new PolicyManager(file.toFile());
        Policy policy = manager.load();
        assertEquals(List.of(), policy.blockedApps);
        policy.blockedApps.add("msedge.exe");
        manager.save(policy);
        assertEquals(List.of("msedge.exe"), manager.load().blockedApps);
    }
}
