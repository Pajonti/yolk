package eu.pajonti.yolk.security;

import eu.pajonti.yolk.jooq.tables.ApiKeys;
import eu.pajonti.yolk.jooq.tables.records.ApiKeysRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class ApiKeyService {

    public record ApiKeyView(
            String id,
            String userId,
            String name,
            String description,
            String keyPrefix,
            boolean active,
            String expiresAt,
            String lastUsedAt,
            String createdAt
    ) {}

    public record CreatedApiKey(ApiKeyView key, String rawSecret) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final UserService userService;

    public ApiKeyService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            UserService userService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.userService = userService;
    }

    @Transactional
    public CreatedApiKey createKey(String targetUserId, String createdByUserId, String name, String description, String expiresAtIso) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("API key name is required");
        }
        if (userService.findRecordById(targetUserId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target user not found");
        }
        if (expiresAtIso != null && !expiresAtIso.isBlank()) {
            Instant.parse(expiresAtIso); // validate ISO-8601
        }

        String id = UUID.randomUUID().toString();
        String rawSecret = "yk_" + crypto.randomToken(32);
        String prefix = rawSecret.substring(0, 11);
        String now = Instant.now().toString();

        writeDsl.insertInto(ApiKeys.API_KEYS)
                .set(ApiKeys.API_KEYS.ID, id)
                .set(ApiKeys.API_KEYS.USER_ID, targetUserId)
                .set(ApiKeys.API_KEYS.CREATED_BY_USER_ID, createdByUserId)
                .set(ApiKeys.API_KEYS.NAME, name.trim())
                .set(ApiKeys.API_KEYS.DESCRIPTION, description == null ? null : description.trim())
                .set(ApiKeys.API_KEYS.KEY_PREFIX, prefix)
                .set(ApiKeys.API_KEYS.KEY_HASH, crypto.sha256Hex(rawSecret))
                .set(ApiKeys.API_KEYS.IS_ACTIVE, 1)
                .set(ApiKeys.API_KEYS.EXPIRES_AT, expiresAtIso == null || expiresAtIso.isBlank() ? null : expiresAtIso)
                .set(ApiKeys.API_KEYS.CREATED_AT, now)
                .execute();

        ApiKeyView view = new ApiKeyView(id, targetUserId, name.trim(), description, prefix, true, expiresAtIso, null, now);
        return new CreatedApiKey(view, rawSecret);
    }

    public Optional<YolkPrincipal> authenticateApiKey(String rawKey) {
        if (rawKey == null || !rawKey.startsWith("yk_")) {
            return Optional.empty();
        }
        String hash = crypto.sha256Hex(rawKey);
        Optional<ApiKeysRecord> opt = readDsl.selectFrom(ApiKeys.API_KEYS)
                .where(ApiKeys.API_KEYS.KEY_HASH.eq(hash))
                .fetchOptional();
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        ApiKeysRecord key = opt.get();
        if (key.getIsActive() != 1) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        if (key.getExpiresAt() != null && Instant.parse(key.getExpiresAt()).isBefore(now)) {
            writeDsl.update(ApiKeys.API_KEYS)
                    .set(ApiKeys.API_KEYS.IS_ACTIVE, 0)
                    .where(ApiKeys.API_KEYS.ID.eq(key.getId()))
                    .execute();
            return Optional.empty();
        }

        Optional<UsersRecord> userOpt = userService.findRecordById(key.getUserId());
        if (userOpt.isEmpty() || userOpt.get().getIsActive() != 1) {
            return Optional.empty();
        }

        writeDsl.update(ApiKeys.API_KEYS)
                .set(ApiKeys.API_KEYS.LAST_USED_AT, now.toString())
                .where(ApiKeys.API_KEYS.ID.eq(key.getId()))
                .execute();

        return Optional.of(userService.toPrincipal(userOpt.get(), "apikey:" + key.getId(), YolkPrincipal.AuthSource.API_KEY));
    }

    public List<ApiKeyView> listKeys(String userIdOrNullForAll) {
        var query = readDsl.selectFrom(ApiKeys.API_KEYS);
        var records = userIdOrNullForAll == null
                ? query.orderBy(ApiKeys.API_KEYS.CREATED_AT.desc()).fetch()
                : query.where(ApiKeys.API_KEYS.USER_ID.eq(userIdOrNullForAll)).orderBy(ApiKeys.API_KEYS.CREATED_AT.desc()).fetch();
        return records.map(r -> new ApiKeyView(
                r.getId(),
                r.getUserId(),
                r.getName(),
                r.getDescription(),
                r.getKeyPrefix(),
                r.getIsActive() == 1,
                r.getExpiresAt(),
                r.getLastUsedAt(),
                r.getCreatedAt()
        ));
    }

    @Transactional
    public void setActive(String id, boolean active) {
        int updated = writeDsl.update(ApiKeys.API_KEYS)
                .set(ApiKeys.API_KEYS.IS_ACTIVE, active ? 1 : 0)
                .where(ApiKeys.API_KEYS.ID.eq(id))
                .execute();
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "API key not found");
        }
    }

    @Transactional
    public void deleteKey(String id) {
        int deleted = writeDsl.deleteFrom(ApiKeys.API_KEYS)
                .where(ApiKeys.API_KEYS.ID.eq(id))
                .execute();
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "API key not found");
        }
    }
}
