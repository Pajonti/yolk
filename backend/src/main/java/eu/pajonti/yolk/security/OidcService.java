package eu.pajonti.yolk.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.OidcGroupMappings;
import eu.pajonti.yolk.jooq.tables.OidcSessions;
import eu.pajonti.yolk.jooq.tables.Settings;
import eu.pajonti.yolk.jooq.tables.UserSessions;
import eu.pajonti.yolk.jooq.tables.records.OidcGroupMappingsRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.shared.RealtimeEventBus;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Full OpenID Connect 1.0 service:
 * - Discovery & Diagnostic Tester
 * - Authorization Code + PKCE S256 + state + nonce
 * - JWKS signature verification via Nimbus JOSE JWT
 * - Auto-provisioning + Group Mapping + Anti-lockout guard
 * - Back-Channel Logout 1.0 with Caffeine JTI replay protection & instant WS SESSION_REVOKED
 * - Emergency escape hatch YOLK_FORCE_DISABLE_OIDC=true
 */
@Service
public class OidcService {

    private static final Logger log = LoggerFactory.getLogger(OidcService.class);

    public record OidcConfigView(
            boolean enabled,
            boolean forceDisableEnvActive,
            boolean ssoOnly,
            String buttonLabel,
            String issuerUrl,
            String clientId,
            boolean hasClientSecret,
            String scopes,
            boolean autoProvision,
            String adminGroup,
            String groupClaim
    ) {}

    public record OidcDiscoveryDoc(
            String issuer,
            String authorizationEndpoint,
            String tokenEndpoint,
            String userinfoEndpoint,
            String jwksUri,
            String endSessionEndpoint
    ) {}

    public record OidcDiagnosticResult(
            boolean ok,
            String issuer,
            String authorizationEndpoint,
            String tokenEndpoint,
            String jwksUri,
            int jwkKeyCount,
            String error
    ) {}

    public record OidcFlowStart(String authorizationUrl, String signedFlowCookieValue) {}

    public record GroupMappingView(
            String id,
            String groupName,
            RolePreset rolePreset,
            String permissionsJson,
            String libraryIdsJson
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final UserService userService;
    private final SessionService sessionService;
    private final AuditService auditService;
    private final RealtimeEventBus realtimeEventBus;
    private final YolkProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    private final Cache<String, Boolean> seenLogoutJtis = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(10_000)
            .build();

    public OidcService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            UserService userService,
            SessionService sessionService,
            AuditService auditService,
            RealtimeEventBus realtimeEventBus,
            YolkProperties properties,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.userService = userService;
        this.sessionService = sessionService;
        this.auditService = auditService;
        this.realtimeEventBus = realtimeEventBus;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder().build();
    }

    public OidcConfigView getConfigView() {
        boolean forceDisabled = properties.auth().forceDisableOidc();
        boolean enabledSetting = "true".equalsIgnoreCase(getSetting("oidc.enabled", "false"));
        boolean ssoOnly = !forceDisabled && enabledSetting && "true".equalsIgnoreCase(getSetting("oidc.sso_only", "false"));
        String clientSecret = getSetting("oidc.client_secret", "");
        return new OidcConfigView(
                !forceDisabled && enabledSetting,
                forceDisabled,
                ssoOnly,
                getSetting("oidc.button_label", "Sign in with SSO"),
                getSetting("oidc.issuer_url", ""),
                getSetting("oidc.client_id", ""),
                clientSecret != null && !clientSecret.isBlank(),
                getSetting("oidc.scopes", "openid profile email groups"),
                "true".equalsIgnoreCase(getSetting("oidc.auto_provision", "true")),
                getSetting("oidc.admin_group", ""),
                getSetting("oidc.group_claim", "groups")
        );
    }

    public OidcDiagnosticResult testDiscovery(String overrideIssuerUrl) {
        String issuer = (overrideIssuerUrl != null && !overrideIssuerUrl.isBlank())
                ? overrideIssuerUrl.trim()
                : getSetting("oidc.issuer_url", "").trim();
        if (issuer.isEmpty()) {
            return new OidcDiagnosticResult(false, "", null, null, null, 0, "OIDC issuer URL is not configured");
        }
        try {
            OidcDiscoveryDoc doc = fetchDiscovery(issuer);
            JWKSet jwkSet = fetchJwks(doc.jwksUri());
            return new OidcDiagnosticResult(
                    true,
                    doc.issuer(),
                    doc.authorizationEndpoint(),
                    doc.tokenEndpoint(),
                    doc.jwksUri(),
                    jwkSet.getKeys().size(),
                    null
            );
        } catch (Exception e) {
            return new OidcDiagnosticResult(false, issuer, null, null, null, 0, e.getMessage());
        }
    }

    public OidcFlowStart startAuthorizationFlow(String callbackUrl) {
        OidcConfigView cfg = getConfigView();
        if (!cfg.enabled()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "OIDC is disabled");
        }
        OidcDiscoveryDoc doc = fetchDiscovery(cfg.issuerUrl());
        String state = crypto.randomToken(24);
        String nonce = crypto.randomToken(24);
        String codeVerifier = crypto.randomToken(48);
        String codeChallenge = pkceS256(codeVerifier);

        String authUrl = UriComponentsBuilder.fromUriString(doc.authorizationEndpoint())
                .queryParam("response_type", "code")
                .queryParam("client_id", cfg.clientId())
                .queryParam("redirect_uri", callbackUrl)
                .queryParam("scope", cfg.scopes())
                .queryParam("state", state)
                .queryParam("nonce", nonce)
                .queryParam("code_challenge", codeChallenge)
                .queryParam("code_challenge_method", "S256")
                .build()
                .encode()
                .toUriString();

        long exp = Instant.now().plusSeconds(600).getEpochSecond();
        String flowPayload = state + "|" + nonce + "|" + codeVerifier + "|" + exp;
        String encrypted = crypto.encrypt(flowPayload);
        return new OidcFlowStart(authUrl, encrypted);
    }

    @Transactional
    public SessionService.IssuedSession completeAuthorizationFlow(
            String code,
            String state,
            String encryptedFlowCookie,
            String callbackUrl,
            String ipAddress,
            String userAgent
    ) {
        OidcConfigView cfg = getConfigView();
        if (!cfg.enabled()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "OIDC is disabled");
        }
        if (encryptedFlowCookie == null || encryptedFlowCookie.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing OIDC flow cookie");
        }
        String[] flowParts = crypto.decrypt(encryptedFlowCookie).split("\\|");
        if (flowParts.length != 4) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Corrupted OIDC flow state");
        }
        String expectedState = flowParts[0];
        String expectedNonce = flowParts[1];
        String codeVerifier = flowParts[2];
        long exp = Long.parseLong(flowParts[3]);
        if (!expectedState.equals(state) || Instant.now().getEpochSecond() > exp) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired OIDC state");
        }

        OidcDiscoveryDoc doc = fetchDiscovery(cfg.issuerUrl());
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", callbackUrl);
        form.add("client_id", cfg.clientId());
        form.add("code_verifier", codeVerifier);
        String secret = getDecryptedSetting("oidc.client_secret");
        if (secret != null && !secret.isBlank()) {
            form.add("client_secret", secret);
        }

        URI tokenUri = URI.create(doc.tokenEndpoint());
        validateOidcUri(tokenUri);
        String tokenBody = restClient.post()
                .uri(tokenUri)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(String.class);

        try {
            JsonNode tokenJson = objectMapper.readTree(tokenBody);
            String idTokenRaw = tokenJson.path("id_token").asText("");
            if (idTokenRaw.isBlank()) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC provider did not return an id_token");
            }
            JWTClaimsSet claims = verifyJwt(idTokenRaw, doc, cfg.clientId());
            if (!expectedNonce.equals(claims.getStringClaim("nonce"))) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC nonce mismatch");
            }

            String sub = claims.getSubject();
            String issuer = claims.getIssuer();
            String email = claims.getStringClaim("email");
            String preferredUsername = claims.getStringClaim("preferred_username");
            String name = claims.getStringClaim("name");
            String sid = claims.getStringClaim("sid");
            List<String> groups = extractGroups(claims, cfg.groupClaim());

            UsersRecord user = resolveOrProvisionOidcUser(issuer, sub, preferredUsername, name, email, groups, cfg, ipAddress, userAgent);
            if (user.getIsActive() != 1) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "User account is disabled");
            }

            SessionService.IssuedSession issued = sessionService.createSession(user, true, ipAddress, userAgent);

            writeDsl.insertInto(OidcSessions.OIDC_SESSIONS)
                    .set(OidcSessions.OIDC_SESSIONS.ID, UUID.randomUUID().toString())
                    .set(OidcSessions.OIDC_SESSIONS.USER_ID, user.getId())
                    .set(OidcSessions.OIDC_SESSIONS.USER_SESSION_ID, issued.sessionId())
                    .set(OidcSessions.OIDC_SESSIONS.OIDC_SID, sid)
                    .set(OidcSessions.OIDC_SESSIONS.OIDC_SUB, sub)
                    .set(OidcSessions.OIDC_SESSIONS.OIDC_ISSUER, issuer)
                    .set(OidcSessions.OIDC_SESSIONS.ID_TOKEN_HINT, crypto.encrypt(idTokenRaw))
                    .set(OidcSessions.OIDC_SESSIONS.REVOKED, 0)
                    .set(OidcSessions.OIDC_SESSIONS.EXPIRES_AT, Instant.now().plus(issued.refreshMaxAge()).toString())
                    .set(OidcSessions.OIDC_SESSIONS.CREATED_AT, Instant.now().toString())
                    .execute();

            auditService.record(AuditAction.OIDC_LOGIN_SUCCESS, "INFO",
                    userService.toPrincipal(user, issued.sessionId(), YolkPrincipal.AuthSource.COOKIE),
                    "USER", user.getId(), ipAddress, userAgent, Map.of("issuer", issuer));
            return issued;
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            auditService.recordAnonymous(AuditAction.OIDC_LOGIN_FAILED, "WARN", null, ipAddress, userAgent, Map.of("error", e.getMessage()));
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC authentication failed: " + e.getMessage(), e);
        }
    }

    /**
     * OpenID Connect Back-Channel Logout 1.0 endpoint handler.
     */
    @Transactional
    public void handleBackchannelLogout(String logoutTokenRaw, String ipAddress) {
        OidcConfigView cfg = getConfigView();
        if (!cfg.enabled() || logoutTokenRaw == null || logoutTokenRaw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid logout_token");
        }
        try {
            OidcDiscoveryDoc doc = fetchDiscovery(cfg.issuerUrl());
            JWTClaimsSet claims = verifyJwt(logoutTokenRaw, doc, cfg.clientId());

            if (claims.getClaim("nonce") != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "logout_token must not contain nonce");
            }
            Object events = claims.getClaim("events");
            if (!(events instanceof Map<?, ?> map) || !map.containsKey("http://schemas.openid.net/event/backchannel-logout")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing backchannel-logout event claim");
            }
            String jti = claims.getJWTID();
            if (jti != null && seenLogoutJtis.getIfPresent(jti) != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Replayed logout_token jti");
            }
            if (jti != null) {
                seenLogoutJtis.put(jti, Boolean.TRUE);
            }

            String sid = claims.getStringClaim("sid");
            String sub = claims.getSubject();
            String issuer = claims.getIssuer();
            if (sid == null && sub == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "logout_token requires sid or sub");
            }

            var matching = sid != null
                    ? readDsl.selectFrom(OidcSessions.OIDC_SESSIONS)
                        .where(OidcSessions.OIDC_SESSIONS.OIDC_SID.eq(sid)
                                .and(OidcSessions.OIDC_SESSIONS.OIDC_ISSUER.eq(issuer)))
                        .fetch()
                    : readDsl.selectFrom(OidcSessions.OIDC_SESSIONS)
                        .where(OidcSessions.OIDC_SESSIONS.OIDC_SUB.eq(sub)
                                .and(OidcSessions.OIDC_SESSIONS.OIDC_ISSUER.eq(issuer)))
                        .fetch();

            for (var oidcSession : matching) {
                writeDsl.update(OidcSessions.OIDC_SESSIONS)
                        .set(OidcSessions.OIDC_SESSIONS.REVOKED, 1)
                        .where(OidcSessions.OIDC_SESSIONS.ID.eq(oidcSession.getId()))
                        .execute();
                if (oidcSession.getUserSessionId() != null) {
                    writeDsl.deleteFrom(UserSessions.USER_SESSIONS)
                            .where(UserSessions.USER_SESSIONS.ID.eq(oidcSession.getUserSessionId()))
                            .execute();
                }
                realtimeEventBus.sendToUser(oidcSession.getUserId(), "SESSION_REVOKED", Map.of("reason", "oidc_backchannel_logout"));
                auditService.recordAnonymous(AuditAction.OIDC_BACKCHANNEL_LOGOUT, "INFO", oidcSession.getUserId(), ipAddress, null,
                        Map.of("sid", String.valueOf(sid), "sub", String.valueOf(sub)));
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Back-channel logout rejected: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid logout_token: " + e.getMessage());
        }
    }

    public List<GroupMappingView> listGroupMappings() {
        return readDsl.selectFrom(OidcGroupMappings.OIDC_GROUP_MAPPINGS)
                .orderBy(OidcGroupMappings.OIDC_GROUP_MAPPINGS.GROUP_NAME.asc())
                .fetch(r -> new GroupMappingView(
                        r.getId(),
                        r.getGroupName(),
                        RolePreset.parse(r.getRolePreset()),
                        r.getPermissionsJson(),
                        r.getLibraryIdsJson()
                ));
    }

    @Transactional
    public GroupMappingView upsertGroupMapping(String groupName, RolePreset rolePreset, String permissionsJson, String libraryIdsJson) {
        if (rolePreset == RolePreset.ROOT) {
            throw new IllegalArgumentException("Group mapping cannot assign ROOT preset");
        }
        String now = Instant.now().toString();
        String id = UUID.randomUUID().toString();
        writeDsl.insertInto(OidcGroupMappings.OIDC_GROUP_MAPPINGS)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.ID, id)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.GROUP_NAME, groupName.trim())
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.ROLE_PRESET, rolePreset.name())
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.PERMISSIONS_JSON, permissionsJson == null ? "{}" : permissionsJson)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.LIBRARY_IDS_JSON, libraryIdsJson == null ? "[]" : libraryIdsJson)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.CREATED_AT, now)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.UPDATED_AT, now)
                .onConflict(OidcGroupMappings.OIDC_GROUP_MAPPINGS.GROUP_NAME)
                .doUpdate()
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.ROLE_PRESET, rolePreset.name())
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.PERMISSIONS_JSON, permissionsJson == null ? "{}" : permissionsJson)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.LIBRARY_IDS_JSON, libraryIdsJson == null ? "[]" : libraryIdsJson)
                .set(OidcGroupMappings.OIDC_GROUP_MAPPINGS.UPDATED_AT, now)
                .execute();

        OidcGroupMappingsRecord saved = writeDsl.selectFrom(OidcGroupMappings.OIDC_GROUP_MAPPINGS)
                .where(OidcGroupMappings.OIDC_GROUP_MAPPINGS.GROUP_NAME.eq(groupName.trim()))
                .fetchSingle();
        return new GroupMappingView(saved.getId(), saved.getGroupName(), RolePreset.parse(saved.getRolePreset()),
                saved.getPermissionsJson(), saved.getLibraryIdsJson());
    }

    @Transactional
    public void deleteGroupMapping(String id) {
        writeDsl.deleteFrom(OidcGroupMappings.OIDC_GROUP_MAPPINGS)
                .where(OidcGroupMappings.OIDC_GROUP_MAPPINGS.ID.eq(id))
                .execute();
    }

    private UsersRecord resolveOrProvisionOidcUser(
            String issuer,
            String sub,
            String preferredUsername,
            String displayName,
            String email,
            List<String> groups,
            OidcConfigView cfg,
            String ipAddress,
            String userAgent
    ) {
        Optional<UsersRecord> byOidc = userService.findRecordByOidc(issuer, sub);
        if (byOidc.isPresent()) {
            return byOidc.get();
        }
        // Link existing local account by verified email if present
        if (email != null && !email.isBlank()) {
            Optional<UsersRecord> byEmail = userService.findRecordByEmail(email);
            if (byEmail.isPresent()) {
                userService.linkOidcIdentity(byEmail.get().getId(), issuer, sub);
                return userService.findRecordById(byEmail.get().getId()).orElseThrow();
            }
        }
        if (!cfg.autoProvision()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "OIDC auto-provisioning is disabled");
        }

        RolePreset targetPreset = resolvePresetFromGroups(groups, cfg.adminGroup());
        String username = deriveSafeUsername(preferredUsername, email, sub);
        var created = userService.createUser(username, displayName, email, null, targetPreset, null, "OIDC", issuer, sub);
        auditService.recordAnonymous(AuditAction.OIDC_USER_PROVISIONED, "INFO", created.username(), ipAddress, userAgent,
                Map.of("issuer", issuer, "rolePreset", targetPreset.name()));
        return userService.findRecordById(created.id()).orElseThrow();
    }

    private RolePreset resolvePresetFromGroups(List<String> groups, String adminGroup) {
        if (adminGroup != null && !adminGroup.isBlank() && groups.contains(adminGroup)) {
            return RolePreset.ADMIN;
        }
        for (GroupMappingView m : listGroupMappings()) {
            if (groups.contains(m.groupName())) {
                return m.rolePreset();
            }
        }
        return RolePreset.USER;
    }

    private String deriveSafeUsername(String preferredUsername, String email, String sub) {
        String base = preferredUsername != null && !preferredUsername.isBlank()
                ? preferredUsername
                : (email != null && email.contains("@") ? email.substring(0, email.indexOf('@')) : "oidc_" + sub.substring(0, Math.min(8, sub.length())));
        String sanitized = base.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (sanitized.length() < 2) {
            sanitized = "user_" + sanitized;
        }
        String candidate = sanitized;
        int suffix = 1;
        while (userService.findRecordByUsername(candidate).isPresent()) {
            candidate = sanitized + "_" + suffix++;
        }
        return candidate;
    }

    private OidcDiscoveryDoc fetchDiscovery(String issuerUrl) {
        String normalized = issuerUrl.endsWith("/") ? issuerUrl.substring(0, issuerUrl.length() - 1) : issuerUrl;
        URI uri = URI.create(normalized + "/.well-known/openid-configuration");
        validateOidcUri(uri);
        String body = restClient.get().uri(uri).retrieve().body(String.class);
        try {
            JsonNode node = objectMapper.readTree(body);
            return new OidcDiscoveryDoc(
                    node.path("issuer").asText(normalized),
                    node.path("authorization_endpoint").asText(),
                    node.path("token_endpoint").asText(),
                    node.path("userinfo_endpoint").asText(""),
                    node.path("jwks_uri").asText(),
                    node.path("end_session_endpoint").asText("")
            );
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse OIDC discovery document from " + uri, e);
        }
    }

    private JWKSet fetchJwks(String jwksUri) throws Exception {
        URI uri = URI.create(jwksUri);
        validateOidcUri(uri);
        String body = restClient.get().uri(uri).retrieve().body(String.class);
        return JWKSet.parse(body);
    }

    private JWTClaimsSet verifyJwt(String rawJwt, OidcDiscoveryDoc doc, String expectedClientId) throws Exception {
        SignedJWT signedJwt = SignedJWT.parse(rawJwt);
        JWKSet jwkSet = fetchJwks(doc.jwksUri());
        String kid = signedJwt.getHeader().getKeyID();
        List<JWK> candidates = kid != null
                ? jwkSet.getKeys().stream().filter(k -> kid.equals(k.getKeyID())).toList()
                : jwkSet.getKeys();
        boolean verified = false;
        for (JWK jwk : candidates) {
            JWSVerifier verifier = switch (jwk) {
                case RSAKey rsa -> new RSASSAVerifier(rsa);
                case ECKey ec -> new ECDSAVerifier(ec);
                default -> null;
            };
            if (verifier != null && signedJwt.verify(verifier)) {
                verified = true;
                break;
            }
        }
        if (!verified) {
            throw new SecurityException("JWT signature verification failed against provider JWKS");
        }
        JWTClaimsSet claims = signedJwt.getJWTClaimsSet();
        if (claims.getExpirationTime() == null || claims.getExpirationTime().before(new Date())) {
            throw new SecurityException("JWT token is expired");
        }
        if (!doc.issuer().equals(claims.getIssuer())) {
            throw new SecurityException("JWT issuer mismatch");
        }
        if (claims.getAudience() == null || !claims.getAudience().contains(expectedClientId)) {
            throw new SecurityException("JWT audience does not contain client_id");
        }
        return claims;
    }

    private List<String> extractGroups(JWTClaimsSet claims, String claimName) {
        Object raw = claims.getClaim(claimName == null || claimName.isBlank() ? "groups" : claimName);
        List<String> out = new ArrayList<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null) {
                    out.add(item.toString());
                }
            }
        }
        return out;
    }

    private void validateOidcUri(URI uri) {
        if (!properties.ssrf().oidcAllowUnsafeHosts()) {
            ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
        }
    }

    private String pkceS256(String verifier) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest(verifier.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String getSetting(String key, String fallback) {
        String val = readDsl.select(Settings.SETTINGS.VALUE)
                .from(Settings.SETTINGS)
                .where(Settings.SETTINGS.KEY.eq(key))
                .fetchOneInto(String.class);
        return (val == null || val.isBlank()) ? fallback : val;
    }

    private String getDecryptedSetting(String key) {
        String val = getSetting(key, "");
        return val.isEmpty() ? "" : crypto.decrypt(val);
    }
}
