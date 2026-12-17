package eu.pajonti.yolk.security;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.users.UserService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecurityAndAuthIntegrationTest {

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
    Argon2PasswordService passwordService;

    @Autowired
    SecretCryptoService cryptoService;

    @Autowired
    SsrfGuard ssrfGuard;

    @Autowired
    ContentRestrictionService restrictionService;

    @Autowired
    UserService userService;

    @Autowired
    AuthRateLimiter rateLimiter;

    @Test
    @Order(1)
    void setupLoginCsrfRefreshGraceAndPasswordEpochInvalidation() throws Exception {
        // 1. Before setup: uninitialized
        mvc.perform(get("/api/v1/auth/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initialized").value(false));

        // 2. Setup root user
        MvcResult setupRes = mvc.perform(post("/api/v1/setup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"rootadmin","displayName":"Root","email":"root@yolk.local","password":"SuperSecurePassword1!"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.rolePreset").value("ROOT"))
                .andReturn();

        // Duplicate setup MUST fail with 409
        mvc.perform(post("/api/v1/setup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"second","password":"SuperSecurePassword1!"}
                                """))
                .andExpect(status().isConflict());

        Cookie sessionCookie = extractCookieFromSetCookie(setupRes, SessionService.COOKIE_SESSION);
        Cookie refreshCookie = extractCookieFromSetCookie(setupRes, SessionService.COOKIE_REFRESH);
        Cookie csrfCookie = extractCookieFromSetCookie(setupRes, SessionService.COOKIE_CSRF);
        assertThat(sessionCookie).isNotNull();
        assertThat(refreshCookie).isNotNull();
        assertThat(csrfCookie).isNotNull();

        // 3. Authenticated GET /api/v1/me works with cookie
        mvc.perform(get("/api/v1/me").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("rootadmin"));

        // 4. Mutation without CSRF headers MUST be rejected 403
        mvc.perform(post("/api/v1/users")
                        .cookie(sessionCookie, csrfCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"bob","password":"BobPassword123!","rolePreset":"REQUESTER"}
                                """))
                .andExpect(status().isForbidden());

        // 5. Mutation WITH valid double-submit CSRF + X-Requested-With succeeds
        mvc.perform(post("/api/v1/users")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"requester1","password":"ReqPassword123!","rolePreset":"REQUESTER"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.rolePreset").value("REQUESTER"));

        // 6. Refresh token rotation + 10-minute grace window on old refresh token
        MvcResult refresh1 = mvc.perform(post("/api/v1/auth/refresh").cookie(refreshCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refreshed").value(true))
                .andReturn();
        Cookie rotatedRefresh = extractCookieFromSetCookie(refresh1, SessionService.COOKIE_REFRESH);
        assertThat(rotatedRefresh.getValue()).isNotEqualTo(refreshCookie.getValue());

        // Reusing previous refresh token within grace window MUST still succeed
        mvc.perform(post("/api/v1/auth/refresh").cookie(refreshCookie))
                .andExpect(status().isOk());

        // 7. Password change increments session_epoch and invalidates old sessionCookie
        MvcResult pwdRes = mvc.perform(post("/api/v1/me/password")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-CSRF-Token", csrfCookie.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"currentPassword":"SuperSecurePassword1!","newPassword":"BrandNewPassword2!"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionEpoch").value(2))
                .andReturn();

        // Old cookie from epoch 1 MUST now be rejected 401
        mvc.perform(get("/api/v1/me").cookie(sessionCookie))
                .andExpect(status().isUnauthorized());

        // New cookie from epoch 2 works
        Cookie newSessionCookie = extractCookieFromSetCookie(pwdRes, SessionService.COOKIE_SESSION);
        mvc.perform(get("/api/v1/me").cookie(newSessionCookie))
                .andExpect(status().isOk());
    }

    @Test
    @Order(2)
    void requesterClosedAllowlistAndApiKeyAuthRules() throws Exception {
        rateLimiter.clearAll();
        // Login as requester1
        MvcResult reqLogin = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"requester1","password":"ReqPassword123!"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        Cookie reqCookie = extractCookieFromSetCookie(reqLogin, SessionService.COOKIE_SESSION);

        // Allowed: /api/v1/me
        mvc.perform(get("/api/v1/me").cookie(reqCookie))
                .andExpect(status().isOk());

        // Denied by closed-by-default RequesterAllowListFilter: /api/v1/users & /api/v1/audit-logs
        mvc.perform(get("/api/v1/users").cookie(reqCookie))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/audit-logs").cookie(reqCookie))
                .andExpect(status().isForbidden());

        // Login as rootadmin and create an API key
        MvcResult adminLogin = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"rootadmin","password":"BrandNewPassword2!"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        Cookie adminCookie = extractCookieFromSetCookie(adminLogin, SessionService.COOKIE_SESSION);
        Cookie adminCsrf = extractCookieFromSetCookie(adminLogin, SessionService.COOKIE_CSRF);

        MvcResult keyRes = mvc.perform(post("/api/v1/api-keys")
                        .cookie(adminCookie, adminCsrf)
                        .header("X-CSRF-Token", adminCsrf.getValue())
                        .header("X-Requested-With", "yolk-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"CI Test Key","description":"Automated test"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode keyJson = objectMapper.readTree(keyRes.getResponse().getContentAsString());
        String rawSecret = keyJson.path("rawSecret").asText();
        String keyId = keyJson.path("key").path("id").asText();
        assertThat(rawSecret).startsWith("yk_");

        // Header X-Api-Key authenticates cleanly (and bypasses browser CSRF)
        mvc.perform(get("/api/v1/audit-logs").header("X-Api-Key", rawSecret))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").isNumber());

        // ?apikey= query param on mutating requests MUST be rejected 400
        mvc.perform(delete("/api/v1/api-keys/" + keyId).queryParam("apikey", rawSecret))
                .andExpect(status().isBadRequest());
    }

    @Test
    @Order(3)
    void unitGuardsArgon2CryptoSsrfProxyFailClosedAndRestrictions() throws Exception {
        // Argon2id verifyOrDummy + bounds
        assertThat(passwordService.verifyOrDummy("anything", null)).isFalse();
        assertThat(passwordService.verifyOrDummy("anything", "$argon2id$v=19$m=99999999,t=1,p=1$aaa$bbb")).isFalse();

        // AES-GCM roundtrip & deterministic secret redaction
        String enc = cryptoService.encrypt("my-oidc-secret");
        assertThat(enc).startsWith("enc:v1:");
        assertThat(cryptoService.decrypt(enc)).isEqualTo("my-oidc-secret");

        String redacted = cryptoService.redactText("https://user:s3cr3t@indexer.local/api?apikey=abc123&q=dune");
        assertThat(redacted).doesNotContain("s3cr3t").doesNotContain("abc123").contains("REDACTED-");

        // SSRF 4-level policy checks
        assertThat(ssrfGuard.isAddressAllowed(InetAddress.getByName("127.0.0.1"), SsrfGuard.Policy.STRICT)).isFalse();
        assertThat(ssrfGuard.isAddressAllowed(InetAddress.getByName("192.168.1.10"), SsrfGuard.Policy.STRICT)).isFalse();
        assertThat(ssrfGuard.isAddressAllowed(InetAddress.getByName("169.254.169.254"), SsrfGuard.Policy.SERVICE)).isFalse();
        assertThat(ssrfGuard.isAddressAllowed(InetAddress.getByName("192.168.1.10"), SsrfGuard.Policy.LAN)).isTrue();
        assertThat(ssrfGuard.isAddressAllowed(InetAddress.getByName("127.0.0.1"), SsrfGuard.Policy.LAN_LOOPBACK)).isTrue();
        assertThat(ssrfGuard.isAddressAllowed(InetAddress.getByName("93.184.216.34"), SsrfGuard.Policy.STRICT)).isTrue();

        // ContentRestriction ALLOW_ONLY + EXCLUDE evaluation
        var rules = List.of(
                new ContentRestrictionService.RestrictionRule("1", ContentRestrictionService.RestrictionType.TAG, ContentRestrictionService.RestrictionMode.EXCLUDE, "nsfw"),
                new ContentRestrictionService.RestrictionRule("2", ContentRestrictionService.RestrictionType.TAG, ContentRestrictionService.RestrictionMode.ALLOW_ONLY, "scifi")
        );
        assertThat(restrictionService.isAllowed(rules, ContentRestrictionService.RestrictionType.TAG, Set.of("scifi"))).isTrue();
        assertThat(restrictionService.isAllowed(rules, ContentRestrictionService.RestrictionType.TAG, Set.of("scifi", "nsfw"))).isFalse();
        assertThat(restrictionService.isAllowed(rules, ContentRestrictionService.RestrictionType.TAG, Set.of("romance"))).isFalse();

        // Fail-closed proxy mode startup check
        YolkProperties badProxyProps = new YolkProperties(
                "0.1", tempDir.toString(), "", "", "", YolkProperties.StorageMode.LOCAL,
                new YolkProperties.AuthProperties("proxy", "", "", false, 12, 30, 10, false,
                        "Remote-User", "Remote-Email", "Remote-Name", "Remote-Groups", "", false),
                new YolkProperties.SqliteProperties(6, 5000, 32000, 0),
                new YolkProperties.SsrfProperties(false, false),
                new YolkProperties.BackupProperties(7, "0 0 3 * * *"),
                new YolkProperties.LogProperties(1000, 14)
        );
        SecurityConfig badConfig = new SecurityConfig(badProxyProps, null, null, userService, null, null);
        assertThatThrownBy(badConfig::validateStartupSecurityPosture)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Fail-closed");
    }

    private Cookie extractCookieFromSetCookie(MvcResult res, String name) {
        List<String> headers = res.getResponse().getHeaders("Set-Cookie");
        for (String h : headers) {
            if (h.startsWith(name + "=")) {
                String val = h.substring((name + "=").length()).split(";")[0];
                return new Cookie(name, val);
            }
        }
        return null;
    }
}
