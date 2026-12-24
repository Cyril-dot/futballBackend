package com.speedbet.api.config;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public build marker so deploys can be verified live without guessing.
 * Returns only the service name and the git commit Render built from
 * (RENDER_GIT_COMMIT is set by Render at deploy time). No secrets.
 */
@RestController
public class VersionController {

    @GetMapping("/api/version")
    public Map<String, String> version() {
        String commit = System.getenv("RENDER_GIT_COMMIT");
        if (commit == null || commit.isBlank()) {
            commit = "unknown";
        }
        Map<String, String> body = new LinkedHashMap<>();
        body.put("service", "futballBackend");
        body.put("commit", commit.trim());
        return body;
    }
}
