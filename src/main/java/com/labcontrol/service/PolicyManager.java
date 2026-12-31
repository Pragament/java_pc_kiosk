package com.labcontrol.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labcontrol.model.Policy;

import java.io.File;

public class PolicyManager {
    private final ObjectMapper mapper = new ObjectMapper();
    private final File file;

    public PolicyManager() {
        this(new File("policy.json"));
    }

    PolicyManager(File file) {
        this.file = file;
    }

    /** A new policy file blocks nothing. In a class, the teacher decides. */
    public Policy createDefaultPolicy() {
        Policy policy = new Policy();
        policy.mode = "LOCKED";
        save(policy);
        return policy;
    }

    public Policy load() {
        try {
            if (!file.exists()) {
                return createDefaultPolicy();
            }
            Policy policy = mapper.readValue(file, Policy.class);
            if (policy.blockedApps == null) {
                policy.blockedApps = new java.util.ArrayList<>();
            }
            if ("OPEN".equals(policy.mode)) {
                policy.mode = "LOCKED";
            }
            return policy;
        } catch (Exception e) {
            return createDefaultPolicy();
        }
    }

    public void save(Policy policy) {
        try {
            mapper.writerWithDefaultPrettyPrinter()
                    .writeValue(file, policy);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
