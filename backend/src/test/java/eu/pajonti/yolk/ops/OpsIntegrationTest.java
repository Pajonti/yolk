package eu.pajonti.yolk.ops;

import eu.pajonti.yolk.security.SessionService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OpsIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempDir.toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    SettingsRegistry settingsRegistry;

    @Test
    void healthSettingsSecretMaskingVacuumBackupRestoreStagingAndDynamicLogs() throws Exception {
        // 1. Public health endpoints
        mvc.perform(get("/health/live"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/health/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.database").value("UP"));

        // 2. Setup root user to get admin cookies
        MvcResult setupRes = mvc.perform(post("/api/v1/setup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"opsadmin","password":"OpsPassword123!"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Cookie session = extractCookie(setupRes, SessionService.COOKIE_SESSION);
        Cookie csrf = extractCookie(setupRes, SessionService.COOKIE_CSRF);

        // 3. Settings update + write-only secret masking + search
        mvc.perform(patch("/api/v1/settings")
                        .cookie(session, csrf)
                        .header("X-CSRF-Token", csrf.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"instance.name":"Yolk Maison","oidc.client_secret":"top-secret-client-val"}
                                """))
                .andExpect(status().isOk());

        // Secret is decrypted internally, but masked in GET /api/v1/settings
        assertThat(settingsRegistry.getString("oidc.client_secret")).isEqualTo("top-secret-client-val");
        mvc.perform(get("/api/v1/settings").queryParam("q", "oidc.client_secret").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].secret").value(true))
                .andExpect(jsonPath("$[0].hasValue").value(true))
                .andExpect(jsonPath("$[0].value").value("••••••••"));

        // Public settings expose instance.name but NEVER oidc.client_secret
        mvc.perform(get("/api/v1/public-settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['instance.name']").value("Yolk Maison"))
                .andExpect(jsonPath("$['oidc.client_secret']").doesNotExist());

        // 4. Online VACUUM INTO backup + restore staging requires X-Confirm-Restore: true
        MvcResult backupRes = mvc.perform(post("/api/v1/system/backups")
                        .cookie(session, csrf)
                        .header("X-CSRF-Token", csrf.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"label":"phase0_check"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode backupJson = objectMapper.readTree(backupRes.getResponse().getContentAsString());
        String fileName = backupJson.path("fileName").asText();
        assertThat(fileName).contains("phase0_check").endsWith(".db");
        assertThat(backupJson.path("sizeBytes").asLong()).isGreaterThan(0);

        // Without confirmation header -> 400
        mvc.perform(post("/api/v1/system/backups/" + fileName + "/restore")
                        .cookie(session, csrf)
                        .header("X-CSRF-Token", csrf.getValue())
                        .header("X-Requested-With", "yolk-ui"))
                .andExpect(status().isBadRequest());

        // With confirmation header -> stages yolk.db.restore-pending
        mvc.perform(post("/api/v1/system/backups/" + fileName + "/restore")
                        .cookie(session, csrf)
                        .header("X-CSRF-Token", csrf.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .header("X-Confirm-Restore", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.staged").value(true));
        assertThat(Files.exists(tempDir.resolve("yolk.db.restore-pending"))).isTrue();

        // 5. DB integrity check + Admin System Health report
        mvc.perform(get("/api/v1/system/db-check").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.integrityOk").value(true))
                .andExpect(jsonPath("$.foreignKeysOk").value(true));

        mvc.perform(get("/api/v1/system/health").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restorePending").value(true))
                .andExpect(jsonPath("$.database.ready").value(true))
                .andExpect(jsonPath("$.binaries").isArray());

        // 6. Hot dynamic log level toggle DEBUG -> INFO
        mvc.perform(put("/api/v1/system/logs/level")
                        .cookie(session, csrf)
                        .header("X-CSRF-Token", csrf.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"level":"DEBUG"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.level").value("DEBUG"));

        mvc.perform(get("/api/v1/system/logs").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentLevel").value("DEBUG"))
                .andExpect(jsonPath("$.items").isArray());
    }

    private Cookie extractCookie(MvcResult res, String name) {
        List<String> headers = res.getResponse().getHeaders("Set-Cookie");
        for (String h : headers) {
            if (h.startsWith(name + "=")) {
                return new Cookie(name, h.substring((name + "=").length()).split(";")[0]);
            }
        }
        return null;
    }
}
