package eu.pajonti.yolk.protocols.koreader;

import eu.pajonti.yolk.jooq.tables.ProtocolCredentials;
import eu.pajonti.yolk.jooq.tables.records.ProtocolCredentialsRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.security.Argon2PasswordService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Unified dedicated credentials manager for OPDS 1.2, Komga API and KOReader Sync (MD5 + Basic Auth).
 * Strictly blocks REQUESTER accounts and enforces protocol-specific permissions.
 */
@Service
public class ProtocolCredentialService {

    public static final Set<String> VALID_PROTOCOLS = Set.of("OPDS", "KOMGA", "KOREADER");
    public static final List<String> VALID_OPDS_SORTS = List.of(
            "added_desc", "added_asc", "title_asc", "title_desc",
            "author_asc", "author_desc", "published_desc", "published_asc", "rating_desc"
    );
    public static final List<String> DEFAULT_OPDS_MENU = List.of(
            "recent", "popular", "top_rated", "random", "libraries",
            "authors", "series", "genres", "tags", "languages", "formats", "shelves", "magic_shelves"
    );

    public record CredentialView(
            String id,
            String protocol,
            String username,
            String opdsSortOrder,
            List<String> opdsMenu,
            boolean active,
            String lastUsedAt,
            String createdAt
    ) {}

    public record UpsertCredentialRequest(
            String protocol,
            String username,
            String password,
            String opdsSortOrder,
            List<String> opdsMenu
    ) {}

    public record AuthOutcome(
            YolkPrincipal principal,
            ProtocolCredentialsRecord credential,
            AuthError error
    ) {}

    public enum AuthError {
        NONE, INVALID, FORBIDDEN_REQUESTER, FORBIDDEN_PERMISSION
    }

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final UserService userService;
    private final Argon2PasswordService passwordService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public ProtocolCredentialService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            UserService userService,
            Argon2PasswordService passwordService,
            AuditService auditService,
            ObjectMapper objectMapper
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.userService = userService;
        this.passwordService = passwordService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    public List<CredentialView> listForUser(YolkPrincipal principal) {
        return readDsl.selectFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.USER_ID.eq(principal.userId()))
                .orderBy(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.asc(), ProtocolCredentials.PROTOCOL_CREDENTIALS.USERNAME.asc())
                .fetch(this::toView);
    }

    @Transactional
    public CredentialView createOrUpdate(YolkPrincipal principal, UpsertCredentialRequest req) {
        if (principal.isRequesterOnly()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requester accounts cannot create protocol credentials");
        }
        String proto = req.protocol() == null ? "" : req.protocol().trim().toUpperCase(Locale.ROOT);
        if (!VALID_PROTOCOLS.contains(proto)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported protocol: " + proto);
        }
        Permission required = requiredPermission(proto);
        if (!principal.has(required)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission " + required.name());
        }
        if (req.username() == null || req.username().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Username is required");
        }
        String uname = req.username().trim();
        String sort = req.opdsSortOrder() != null && VALID_OPDS_SORTS.contains(req.opdsSortOrder())
                ? req.opdsSortOrder() : "added_desc";
        List<String> menu = (req.opdsMenu() != null && !req.opdsMenu().isEmpty()) ? req.opdsMenu() : DEFAULT_OPDS_MENU;
        String menuJson = toJson(menu);
        String now = Instant.now().toString();

        ProtocolCredentialsRecord existing = writeDsl.selectFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.eq(proto))
                .and(ProtocolCredentials.PROTOCOL_CREDENTIALS.USERNAME.eq(uname))
                .fetchOne();

        if (existing != null) {
            if (!existing.getUserId().equals(principal.userId())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Credential username already taken for " + proto);
            }
            var upd = writeDsl.update(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                    .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.OPDS_SORT_ORDER, sort)
                    .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.OPDS_MENU_JSON, menuJson)
                    .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.IS_ACTIVE, 1)
                    .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.UPDATED_AT, now);
            if (req.password() != null && !req.password().isBlank()) {
                upd = upd.set(ProtocolCredentials.PROTOCOL_CREDENTIALS.PASSWORD_HASH, passwordService.hash(req.password()))
                        .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.KOREADER_MD5_HASH, md5Hex(req.password()));
            }
            upd.where(ProtocolCredentials.PROTOCOL_CREDENTIALS.ID.eq(existing.getId())).execute();
            return toView(writeDsl.selectFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                    .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.ID.eq(existing.getId())).fetchOne());
        }

        if (req.password() == null || req.password().length() < 6) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be at least 6 characters");
        }
        String id = UUID.randomUUID().toString();
        writeDsl.insertInto(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.ID, id)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.USER_ID, principal.userId())
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL, proto)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.USERNAME, uname)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.PASSWORD_HASH, passwordService.hash(req.password()))
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.KOREADER_MD5_HASH, md5Hex(req.password()))
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.OPDS_SORT_ORDER, sort)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.OPDS_MENU_JSON, menuJson)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.IS_ACTIVE, 1)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.CREATED_AT, now)
                .set(ProtocolCredentials.PROTOCOL_CREDENTIALS.UPDATED_AT, now)
                .execute();

        auditService.record(AuditAction.PROTOCOL_CREDENTIAL_CREATED, "INFO", principal, "PROTOCOL_CREDENTIAL", id, null, null,
                Map.of("protocol", proto, "username", uname));
        return toView(writeDsl.selectFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteCredential(YolkPrincipal principal, String id) {
        int deleted = writeDsl.deleteFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.ID.eq(id))
                .and(ProtocolCredentials.PROTOCOL_CREDENTIALS.USER_ID.eq(principal.userId()))
                .execute();
        if (deleted == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Credential not found");
    }

    public AuthOutcome authenticateBasic(String protocol, String username, String rawPassword) {
        if (username == null || username.isBlank() || rawPassword == null) {
            return new AuthOutcome(null, null, AuthError.INVALID);
        }
        String proto = protocol.toUpperCase(Locale.ROOT);
        // 1. Check dedicated protocol credential first
        ProtocolCredentialsRecord cred = readDsl.selectFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.eq(proto))
                .and(ProtocolCredentials.PROTOCOL_CREDENTIALS.USERNAME.equalIgnoreCase(username.trim()))
                .and(ProtocolCredentials.PROTOCOL_CREDENTIALS.IS_ACTIVE.eq(1))
                .fetchOne();
        if (cred != null) {
            boolean ok = passwordService.verifyOrDummy(rawPassword, cred.getPasswordHash());
            if (!ok) return new AuthOutcome(null, null, AuthError.INVALID);
            return resolveOutcomeForUser(cred.getUserId(), proto, cred);
        }
        // 2. Fallback to standard Yolk local account credentials for convenience
        Optional<UsersRecord> userOpt = userService.findRecordByUsername(username);
        String hash = userOpt.map(UsersRecord::getPasswordHash).orElse(null);
        boolean ok = passwordService.verifyOrDummy(rawPassword, hash);
        if (!ok || userOpt.isEmpty()) {
            return new AuthOutcome(null, null, AuthError.INVALID);
        }
        return resolveOutcomeForUser(userOpt.get().getId(), proto, null);
    }

    public AuthOutcome authenticateKoReaderMd5(String username, String md5Hex) {
        if (username == null || username.isBlank() || md5Hex == null || md5Hex.isBlank()) {
            return new AuthOutcome(null, null, AuthError.INVALID);
        }
        ProtocolCredentialsRecord cred = readDsl.selectFrom(ProtocolCredentials.PROTOCOL_CREDENTIALS)
                .where(ProtocolCredentials.PROTOCOL_CREDENTIALS.PROTOCOL.eq("KOREADER"))
                .and(ProtocolCredentials.PROTOCOL_CREDENTIALS.USERNAME.equalIgnoreCase(username.trim()))
                .and(ProtocolCredentials.PROTOCOL_CREDENTIALS.IS_ACTIVE.eq(1))
                .fetchOne();
        if (cred == null || cred.getKoreaderMd5Hash() == null) {
            return new AuthOutcome(null, null, AuthError.INVALID);
        }
        if (!MessageDigest.isEqual(
                cred.getKoreaderMd5Hash().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                md5Hex.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII))) {
            return new AuthOutcome(null, null, AuthError.INVALID);
        }
        return resolveOutcomeForUser(cred.getUserId(), "KOREADER", cred);
    }

    public List<String> parseMenu(ProtocolCredentialsRecord cred) {
        if (cred == null || cred.getOpdsMenuJson() == null || cred.getOpdsMenuJson().isBlank()) {
            return DEFAULT_OPDS_MENU;
        }
        try {
            List<String> list = objectMapper.readValue(cred.getOpdsMenuJson(), new TypeReference<>() {});
            return list == null || list.isEmpty() ? DEFAULT_OPDS_MENU : list;
        } catch (Exception e) {
            return DEFAULT_OPDS_MENU;
        }
    }

    private AuthOutcome resolveOutcomeForUser(String userId, String protocol, ProtocolCredentialsRecord cred) {
        Optional<UsersRecord> userOpt = userService.findRecordById(userId);
        if (userOpt.isEmpty()) return new AuthOutcome(null, null, AuthError.INVALID);
        UsersRecord user = userOpt.get();
        if (user.getIsActive() != 1 || user.getIsLocked() == 1) {
            return new AuthOutcome(null, null, AuthError.INVALID);
        }
        YolkPrincipal principal = userService.toPrincipal(user, cred != null ? cred.getId() : null, YolkPrincipal.AuthSource.API_KEY);
        if (principal.isRequesterOnly()) {
            return new AuthOutcome(null, null, AuthError.FORBIDDEN_REQUESTER);
        }
        if (!principal.has(requiredPermission(protocol))) {
            return new AuthOutcome(null, null, AuthError.FORBIDDEN_PERMISSION);
        }
        return new AuthOutcome(principal, cred, AuthError.NONE);
    }

    public static Permission requiredPermission(String protocol) {
        return switch (protocol.toUpperCase(Locale.ROOT)) {
            case "OPDS" -> Permission.CAN_ACCESS_OPDS;
            case "KOMGA" -> Permission.CAN_ACCESS_KOMGA;
            case "KOREADER" -> Permission.CAN_SYNC_KOREADER;
            default -> Permission.CAN_READ;
        };
    }

    public static String md5Hex(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    private CredentialView toView(ProtocolCredentialsRecord r) {
        return new CredentialView(
                r.getId(), r.getProtocol(), r.getUsername(),
                r.getOpdsSortOrder(), parseMenu(r),
                r.getIsActive() == 1, r.getLastUsedAt(), r.getCreatedAt()
        );
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "[]";
        }
    }
}
