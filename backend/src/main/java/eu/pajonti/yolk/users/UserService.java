package eu.pajonti.yolk.users;

import eu.pajonti.yolk.jooq.tables.ApiKeys;
import eu.pajonti.yolk.jooq.tables.ContentRestrictions;
import eu.pajonti.yolk.jooq.tables.OidcSessions;
import eu.pajonti.yolk.jooq.tables.UserPermissions;
import eu.pajonti.yolk.jooq.tables.UserSessions;
import eu.pajonti.yolk.jooq.tables.Users;
import eu.pajonti.yolk.jooq.tables.records.UserPermissionsRecord;
import eu.pajonti.yolk.jooq.tables.records.UsersRecord;
import eu.pajonti.yolk.security.Argon2PasswordService;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.RolePreset;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class UserService {

    public record UserSummary(
            String id,
            String username,
            String displayName,
            String email,
            RolePreset rolePreset,
            boolean active,
            boolean locked,
            boolean mustChangePassword,
            String provisioningMethod,
            String locale,
            String theme,
            String themeAccent,
            boolean oledDark,
            String uiFont,
            Set<Permission> permissions,
            String lastSeenAt,
            String createdAt
    ) {}

    public record DeleteImpact(long activeSessions, long apiKeys, long restrictions) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final Argon2PasswordService passwordService;

    public UserService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            Argon2PasswordService passwordService
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.passwordService = passwordService;
    }

    public boolean isInitialized() {
        Integer count = readDsl.selectCount().from(Users.USERS).fetchOne(0, Integer.class);
        return count != null && count > 0;
    }

    @Transactional
    public UserSummary createRootUser(String username, String displayName, String email, String rawPassword) {
        if (isInitialized()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Instance is already initialized");
        }
        validateUsername(username);
        validatePasswordPolicy(rawPassword);

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String hash = passwordService.hash(rawPassword);

        writeDsl.insertInto(Users.USERS)
                .set(Users.USERS.ID, id)
                .set(Users.USERS.USERNAME, username.trim())
                .set(Users.USERS.DISPLAY_NAME, displayName == null || displayName.isBlank() ? username.trim() : displayName.trim())
                .set(Users.USERS.EMAIL, blankToNull(email))
                .set(Users.USERS.PASSWORD_HASH, hash)
                .set(Users.USERS.ROLE_PRESET, RolePreset.ROOT.name())
                .set(Users.USERS.IS_ACTIVE, 1)
                .set(Users.USERS.IS_LOCKED, 0)
                .set(Users.USERS.MUST_CHANGE_PASSWORD, 0)
                .set(Users.USERS.SESSION_EPOCH, 1)
                .set(Users.USERS.PROVISIONING_METHOD, "LOCAL")
                .set(Users.USERS.LOCALE, "fr")
                .set(Users.USERS.THEME, "system")
                .set(Users.USERS.THEME_ACCENT, "emerald")
                .set(Users.USERS.OLED_DARK, 0)
                .set(Users.USERS.UI_FONT, "default")
                .set(Users.USERS.CREATED_AT, now)
                .set(Users.USERS.UPDATED_AT, now)
                .execute();

        upsertPermissions(id, RolePreset.ROOT.defaultPermissions());
        return getUserSummaryOn(writeDsl, id).orElseThrow();
    }

    @Transactional
    public UserSummary createUser(
            String username,
            String displayName,
            String email,
            String rawPassword,
            RolePreset preset,
            Set<Permission> customPermissions,
            String provisioningMethod,
            String oidcIssuer,
            String oidcSubject
    ) {
        validateUsername(username);
        if (preset == RolePreset.ROOT) {
            throw new IllegalArgumentException("Only one ROOT account can exist");
        }
        if (findRecordByUsername(username).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Username already exists");
        }
        String hash = null;
        if ("LOCAL".equalsIgnoreCase(provisioningMethod)) {
            validatePasswordPolicy(rawPassword);
            hash = passwordService.hash(rawPassword);
        }

        RolePreset effectivePreset = preset == null ? RolePreset.USER : preset;
        Set<Permission> effectivePerms = customPermissions != null ? customPermissions : effectivePreset.defaultPermissions();
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();

        writeDsl.insertInto(Users.USERS)
                .set(Users.USERS.ID, id)
                .set(Users.USERS.USERNAME, username.trim())
                .set(Users.USERS.DISPLAY_NAME, displayName == null || displayName.isBlank() ? username.trim() : displayName.trim())
                .set(Users.USERS.EMAIL, blankToNull(email))
                .set(Users.USERS.PASSWORD_HASH, hash)
                .set(Users.USERS.ROLE_PRESET, effectivePreset.name())
                .set(Users.USERS.IS_ACTIVE, 1)
                .set(Users.USERS.IS_LOCKED, 0)
                .set(Users.USERS.MUST_CHANGE_PASSWORD, 0)
                .set(Users.USERS.SESSION_EPOCH, 1)
                .set(Users.USERS.PROVISIONING_METHOD, provisioningMethod == null ? "LOCAL" : provisioningMethod.toUpperCase())
                .set(Users.USERS.OIDC_ISSUER, blankToNull(oidcIssuer))
                .set(Users.USERS.OIDC_SUBJECT, blankToNull(oidcSubject))
                .set(Users.USERS.LOCALE, "fr")
                .set(Users.USERS.THEME, "system")
                .set(Users.USERS.THEME_ACCENT, "emerald")
                .set(Users.USERS.OLED_DARK, 0)
                .set(Users.USERS.UI_FONT, "default")
                .set(Users.USERS.CREATED_AT, now)
                .set(Users.USERS.UPDATED_AT, now)
                .execute();

        upsertPermissions(id, effectivePerms);
        return getUserSummaryOn(writeDsl, id).orElseThrow();
    }

    public Optional<UsersRecord> findRecordByUsername(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        return readDsl.selectFrom(Users.USERS)
                .where(Users.USERS.USERNAME.equalIgnoreCase(username.trim()))
                .fetchOptional();
    }

    public Optional<UsersRecord> findRecordById(String userId) {
        return readDsl.selectFrom(Users.USERS)
                .where(Users.USERS.ID.eq(userId))
                .fetchOptional();
    }

    public Optional<UsersRecord> findRecordByOidc(String issuer, String subject) {
        return readDsl.selectFrom(Users.USERS)
                .where(Users.USERS.OIDC_ISSUER.eq(issuer).and(Users.USERS.OIDC_SUBJECT.eq(subject)))
                .fetchOptional();
    }

    public Optional<UsersRecord> findRecordByEmail(String email) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return readDsl.selectFrom(Users.USERS)
                .where(Users.USERS.EMAIL.equalIgnoreCase(email.trim()))
                .fetchOptional();
    }

    public Optional<UserSummary> getUserSummary(String userId) {
        return getUserSummaryOn(readDsl, userId);
    }

    private Optional<UserSummary> getUserSummaryOn(DSLContext dsl, String userId) {
        return dsl.selectFrom(Users.USERS)
                .where(Users.USERS.ID.eq(userId))
                .fetchOptional()
                .map(r -> toSummaryOn(dsl, r));
    }

    public List<UserSummary> listUsers() {
        return readDsl.selectFrom(Users.USERS)
                .orderBy(Users.USERS.CREATED_AT.asc())
                .fetch()
                .map(this::toSummary);
    }

    public YolkPrincipal toPrincipal(UsersRecord record, String sessionId, YolkPrincipal.AuthSource source) {
        Set<Permission> perms = loadPermissions(record.getId(), RolePreset.parse(record.getRolePreset()));
        return YolkPrincipal.copyOf(
                record.getId(),
                record.getUsername(),
                record.getDisplayName(),
                record.getEmail(),
                RolePreset.parse(record.getRolePreset()),
                perms,
                sessionId,
                record.getSessionEpoch(),
                source
        );
    }

    public Set<Permission> loadPermissions(String userId, RolePreset preset) {
        if (preset == RolePreset.ROOT) {
            return EnumSet.allOf(Permission.class);
        }
        Optional<UserPermissionsRecord> opt = readDsl.selectFrom(UserPermissions.USER_PERMISSIONS)
                .where(UserPermissions.USER_PERMISSIONS.USER_ID.eq(userId))
                .fetchOptional();
        if (opt.isEmpty()) {
            return preset.defaultPermissions();
        }
        return extractPermissions(opt.get());
    }

    @Transactional
    public UserSummary updateProfile(
            String userId,
            String displayName,
            String email,
            String locale,
            String theme,
            String themeAccent,
            Boolean oledDark,
            String uiFont
    ) {
        UsersRecord existing = findRecordById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));

        writeDsl.update(Users.USERS)
                .set(Users.USERS.DISPLAY_NAME, displayName != null ? displayName.trim() : existing.getDisplayName())
                .set(Users.USERS.EMAIL, email != null ? blankToNull(email) : existing.getEmail())
                .set(Users.USERS.LOCALE, locale != null ? locale.trim() : existing.getLocale())
                .set(Users.USERS.THEME, theme != null ? theme.trim() : existing.getTheme())
                .set(Users.USERS.THEME_ACCENT, themeAccent != null ? themeAccent.trim() : existing.getThemeAccent())
                .set(Users.USERS.OLED_DARK, oledDark != null ? (oledDark ? 1 : 0) : existing.getOledDark())
                .set(Users.USERS.UI_FONT, uiFont != null ? uiFont.trim() : existing.getUiFont())
                .set(Users.USERS.UPDATED_AT, Instant.now().toString())
                .where(Users.USERS.ID.eq(userId))
                .execute();
        return getUserSummaryOn(writeDsl, userId).orElseThrow();
    }

    @Transactional
    public UserSummary adminUpdateUser(
            String userId,
            String displayName,
            String email,
            RolePreset newPreset,
            Boolean active,
            Boolean locked,
            String resetPassword
    ) {
        UsersRecord existing = findRecordById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        RolePreset currentPreset = RolePreset.parse(existing.getRolePreset());

        if (currentPreset == RolePreset.ROOT) {
            if ((newPreset != null && newPreset != RolePreset.ROOT) || Boolean.FALSE.equals(active)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ROOT account cannot be demoted or disabled");
            }
        }
        if (newPreset == RolePreset.ROOT && currentPreset != RolePreset.ROOT) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot promote another account to ROOT");
        }

        // Anti-lockout guard: prevent demoting/disabling the last active admin
        boolean wouldLoseAdmin = (newPreset != null && !newPreset.isAdminOrRoot() && currentPreset.isAdminOrRoot())
                || (Boolean.FALSE.equals(active) && currentPreset.isAdminOrRoot());
        if (wouldLoseAdmin && countActiveAdminsExcluding(userId) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Anti-lockout guard: cannot remove the last active administrator");
        }

        RolePreset effectivePreset = newPreset != null ? newPreset : currentPreset;
        int newEpoch = existing.getSessionEpoch();
        String newHash = existing.getPasswordHash();
        if (resetPassword != null && !resetPassword.isBlank()) {
            validatePasswordPolicy(resetPassword);
            newHash = passwordService.hash(resetPassword);
            newEpoch++;
        }

        writeDsl.update(Users.USERS)
                .set(Users.USERS.DISPLAY_NAME, displayName != null ? displayName.trim() : existing.getDisplayName())
                .set(Users.USERS.EMAIL, email != null ? blankToNull(email) : existing.getEmail())
                .set(Users.USERS.ROLE_PRESET, effectivePreset.name())
                .set(Users.USERS.IS_ACTIVE, active != null ? (active ? 1 : 0) : existing.getIsActive())
                .set(Users.USERS.IS_LOCKED, locked != null ? (locked ? 1 : 0) : existing.getIsLocked())
                .set(Users.USERS.PASSWORD_HASH, newHash)
                .set(Users.USERS.SESSION_EPOCH, newEpoch)
                .set(Users.USERS.UPDATED_AT, Instant.now().toString())
                .where(Users.USERS.ID.eq(userId))
                .execute();

        if (newPreset != null && newPreset != currentPreset) {
            upsertPermissions(userId, newPreset.defaultPermissions());
        }
        if (Boolean.FALSE.equals(active) || (resetPassword != null && !resetPassword.isBlank())) {
            writeDsl.deleteFrom(UserSessions.USER_SESSIONS).where(UserSessions.USER_SESSIONS.USER_ID.eq(userId)).execute();
        }
        return getUserSummaryOn(writeDsl, userId).orElseThrow();
    }

    @Transactional
    public UserSummary updatePermissions(String userId, Set<Permission> permissions) {
        UsersRecord existing = findRecordById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        RolePreset preset = RolePreset.parse(existing.getRolePreset());
        if (preset == RolePreset.ROOT) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ROOT permissions are immutable");
        }
        if (!permissions.contains(Permission.IS_ADMIN) && preset.isAdminOrRoot() && countActiveAdminsExcluding(userId) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Anti-lockout guard: cannot revoke IS_ADMIN from the last administrator");
        }
        upsertPermissions(userId, permissions);
        return getUserSummaryOn(writeDsl, userId).orElseThrow();
    }

    @Transactional
    public int changePassword(String userId, String currentPassword, String newPassword) {
        UsersRecord existing = findRecordById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        if (existing.getIsLocked() == 1) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account profile is locked");
        }
        if (existing.getPasswordHash() != null && !existing.getPasswordHash().isBlank()) {
            if (!passwordService.verifyOrDummy(currentPassword, existing.getPasswordHash())) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Current password is incorrect");
            }
        }
        validatePasswordPolicy(newPassword);
        String newHash = passwordService.hash(newPassword);
        int nextEpoch = existing.getSessionEpoch() + 1;

        writeDsl.update(Users.USERS)
                .set(Users.USERS.PASSWORD_HASH, newHash)
                .set(Users.USERS.SESSION_EPOCH, nextEpoch)
                .set(Users.USERS.MUST_CHANGE_PASSWORD, 0)
                .set(Users.USERS.UPDATED_AT, Instant.now().toString())
                .where(Users.USERS.ID.eq(userId))
                .execute();

        // Invalidate all sessions of this user
        writeDsl.deleteFrom(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.USER_ID.eq(userId))
                .execute();
        return nextEpoch;
    }

    public DeleteImpact previewDelete(String userId) {
        long sessions = readDsl.selectCount().from(UserSessions.USER_SESSIONS)
                .where(UserSessions.USER_SESSIONS.USER_ID.eq(userId)).fetchOne(0, Long.class);
        long keys = readDsl.selectCount().from(ApiKeys.API_KEYS)
                .where(ApiKeys.API_KEYS.USER_ID.eq(userId)).fetchOne(0, Long.class);
        long restrictions = readDsl.selectCount().from(ContentRestrictions.CONTENT_RESTRICTIONS)
                .where(ContentRestrictions.CONTENT_RESTRICTIONS.USER_ID.eq(userId)).fetchOne(0, Long.class);
        return new DeleteImpact(sessions, keys, restrictions);
    }

    @Transactional
    public void deleteUser(String userId, String strategy, String reassignToUserId) {
        UsersRecord existing = findRecordById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        RolePreset preset = RolePreset.parse(existing.getRolePreset());
        if (preset == RolePreset.ROOT) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ROOT account cannot be deleted");
        }
        if (preset.isAdminOrRoot() && countActiveAdminsExcluding(userId) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Anti-lockout guard: cannot delete the last administrator");
        }

        if ("reassign".equalsIgnoreCase(strategy)) {
            if (reassignToUserId == null || reassignToUserId.isBlank() || reassignToUserId.equals(userId)) {
                throw new IllegalArgumentException("Valid reassignTo userId is required for reassign strategy");
            }
            if (findRecordById(reassignToUserId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Target reassign user not found");
            }
            writeDsl.update(ApiKeys.API_KEYS)
                    .set(ApiKeys.API_KEYS.USER_ID, reassignToUserId)
                    .where(ApiKeys.API_KEYS.USER_ID.eq(userId))
                    .execute();
        } else if (!"purge".equalsIgnoreCase(strategy)) {
            throw new IllegalArgumentException("Delete strategy must be 'purge' or 'reassign'");
        }

        writeDsl.deleteFrom(Users.USERS).where(Users.USERS.ID.eq(userId)).execute();
    }

    public void touchLastSeen(String userId) {
        writeDsl.update(Users.USERS)
                .set(Users.USERS.LAST_SEEN_AT, Instant.now().toString())
                .where(Users.USERS.ID.eq(userId))
                .execute();
    }

    @Transactional
    public void linkOidcIdentity(String userId, String issuer, String subject) {
        writeDsl.update(Users.USERS)
                .set(Users.USERS.OIDC_ISSUER, issuer)
                .set(Users.USERS.OIDC_SUBJECT, subject)
                .set(Users.USERS.UPDATED_AT, Instant.now().toString())
                .where(Users.USERS.ID.eq(userId))
                .execute();
    }

    public int countActiveAdminsExcluding(String excludedUserId) {
        Integer count = readDsl.selectCount()
                .from(Users.USERS)
                .where(Users.USERS.IS_ACTIVE.eq(1)
                        .and(Users.USERS.ROLE_PRESET.in(RolePreset.ROOT.name(), RolePreset.ADMIN.name()))
                        .and(Users.USERS.ID.ne(excludedUserId)))
                .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    public void upsertPermissions(String userId, Set<Permission> perms) {
        var up = UserPermissions.USER_PERMISSIONS;
        writeDsl.insertInto(up)
                .set(up.USER_ID, userId)
                .set(up.IS_ADMIN, flag(perms, Permission.IS_ADMIN))
                .set(up.CAN_READ, flag(perms, Permission.CAN_READ))
                .set(up.CAN_LISTEN, flag(perms, Permission.CAN_LISTEN))
                .set(up.CAN_DOWNLOAD, flag(perms, Permission.CAN_DOWNLOAD))
                .set(up.CAN_SEND_EMAIL, flag(perms, Permission.CAN_SEND_EMAIL))
                .set(up.CAN_SHARE_PUBLIC, flag(perms, Permission.CAN_SHARE_PUBLIC))
                .set(up.CAN_CREATE_RSS, flag(perms, Permission.CAN_CREATE_RSS))
                .set(up.CAN_UPLOAD, flag(perms, Permission.CAN_UPLOAD))
                .set(up.CAN_EDIT_METADATA, flag(perms, Permission.CAN_EDIT_METADATA))
                .set(up.CAN_BULK_EDIT, flag(perms, Permission.CAN_BULK_EDIT))
                .set(up.CAN_DELETE_BOOK, flag(perms, Permission.CAN_DELETE_BOOK))
                .set(up.CAN_MANAGE_LIBRARY, flag(perms, Permission.CAN_MANAGE_LIBRARY))
                .set(up.CAN_ACCESS_DROP, flag(perms, Permission.CAN_ACCESS_DROP))
                .set(up.CAN_ORGANIZE_FILES, flag(perms, Permission.CAN_ORGANIZE_FILES))
                .set(up.CAN_RUN_TOOLS, flag(perms, Permission.CAN_RUN_TOOLS))
                .set(up.CAN_MANAGE_PUBLIC_SHELVES, flag(perms, Permission.CAN_MANAGE_PUBLIC_SHELVES))
                .set(up.CAN_REQUEST, flag(perms, Permission.CAN_REQUEST))
                .set(up.CAN_AUTO_APPROVE_REQUEST, flag(perms, Permission.CAN_AUTO_APPROVE_REQUEST))
                .set(up.CAN_MANAGE_REQUESTS, flag(perms, Permission.CAN_MANAGE_REQUESTS))
                .set(up.CAN_MANAGE_ACQUISITION, flag(perms, Permission.CAN_MANAGE_ACQUISITION))
                .set(up.CAN_SYNC_KOBO, flag(perms, Permission.CAN_SYNC_KOBO))
                .set(up.CAN_SYNC_KOREADER, flag(perms, Permission.CAN_SYNC_KOREADER))
                .set(up.CAN_ACCESS_OPDS, flag(perms, Permission.CAN_ACCESS_OPDS))
                .set(up.CAN_ACCESS_KOMGA, flag(perms, Permission.CAN_ACCESS_KOMGA))
                .set(up.CAN_VIEW_OWN_STATS, flag(perms, Permission.CAN_VIEW_OWN_STATS))
                .set(up.CAN_VIEW_LIBRARY_STATS, flag(perms, Permission.CAN_VIEW_LIBRARY_STATS))
                .set(up.CAN_MANAGE_FONTS_ICONS, flag(perms, Permission.CAN_MANAGE_FONTS_ICONS))
                .set(up.CAN_ACCESS_TASKS, flag(perms, Permission.CAN_ACCESS_TASKS))
                .set(up.CAN_MANAGE_METADATA_CONFIG, flag(perms, Permission.CAN_MANAGE_METADATA_CONFIG))
                .set(up.CAN_MANAGE_GLOBAL_SETTINGS, flag(perms, Permission.CAN_MANAGE_GLOBAL_SETTINGS))
                .onConflict(up.USER_ID)
                .doUpdate()
                .set(up.IS_ADMIN, flag(perms, Permission.IS_ADMIN))
                .set(up.CAN_READ, flag(perms, Permission.CAN_READ))
                .set(up.CAN_LISTEN, flag(perms, Permission.CAN_LISTEN))
                .set(up.CAN_DOWNLOAD, flag(perms, Permission.CAN_DOWNLOAD))
                .set(up.CAN_SEND_EMAIL, flag(perms, Permission.CAN_SEND_EMAIL))
                .set(up.CAN_SHARE_PUBLIC, flag(perms, Permission.CAN_SHARE_PUBLIC))
                .set(up.CAN_CREATE_RSS, flag(perms, Permission.CAN_CREATE_RSS))
                .set(up.CAN_UPLOAD, flag(perms, Permission.CAN_UPLOAD))
                .set(up.CAN_EDIT_METADATA, flag(perms, Permission.CAN_EDIT_METADATA))
                .set(up.CAN_BULK_EDIT, flag(perms, Permission.CAN_BULK_EDIT))
                .set(up.CAN_DELETE_BOOK, flag(perms, Permission.CAN_DELETE_BOOK))
                .set(up.CAN_MANAGE_LIBRARY, flag(perms, Permission.CAN_MANAGE_LIBRARY))
                .set(up.CAN_ACCESS_DROP, flag(perms, Permission.CAN_ACCESS_DROP))
                .set(up.CAN_ORGANIZE_FILES, flag(perms, Permission.CAN_ORGANIZE_FILES))
                .set(up.CAN_RUN_TOOLS, flag(perms, Permission.CAN_RUN_TOOLS))
                .set(up.CAN_MANAGE_PUBLIC_SHELVES, flag(perms, Permission.CAN_MANAGE_PUBLIC_SHELVES))
                .set(up.CAN_REQUEST, flag(perms, Permission.CAN_REQUEST))
                .set(up.CAN_AUTO_APPROVE_REQUEST, flag(perms, Permission.CAN_AUTO_APPROVE_REQUEST))
                .set(up.CAN_MANAGE_REQUESTS, flag(perms, Permission.CAN_MANAGE_REQUESTS))
                .set(up.CAN_MANAGE_ACQUISITION, flag(perms, Permission.CAN_MANAGE_ACQUISITION))
                .set(up.CAN_SYNC_KOBO, flag(perms, Permission.CAN_SYNC_KOBO))
                .set(up.CAN_SYNC_KOREADER, flag(perms, Permission.CAN_SYNC_KOREADER))
                .set(up.CAN_ACCESS_OPDS, flag(perms, Permission.CAN_ACCESS_OPDS))
                .set(up.CAN_ACCESS_KOMGA, flag(perms, Permission.CAN_ACCESS_KOMGA))
                .set(up.CAN_VIEW_OWN_STATS, flag(perms, Permission.CAN_VIEW_OWN_STATS))
                .set(up.CAN_VIEW_LIBRARY_STATS, flag(perms, Permission.CAN_VIEW_LIBRARY_STATS))
                .set(up.CAN_MANAGE_FONTS_ICONS, flag(perms, Permission.CAN_MANAGE_FONTS_ICONS))
                .set(up.CAN_ACCESS_TASKS, flag(perms, Permission.CAN_ACCESS_TASKS))
                .set(up.CAN_MANAGE_METADATA_CONFIG, flag(perms, Permission.CAN_MANAGE_METADATA_CONFIG))
                .set(up.CAN_MANAGE_GLOBAL_SETTINGS, flag(perms, Permission.CAN_MANAGE_GLOBAL_SETTINGS))
                .execute();
    }

    private UserSummary toSummary(UsersRecord r) {
        return toSummaryOn(readDsl, r);
    }

    private UserSummary toSummaryOn(DSLContext dsl, UsersRecord r) {
        RolePreset preset = RolePreset.parse(r.getRolePreset());
        Set<Permission> perms = preset == RolePreset.ROOT
                ? EnumSet.allOf(Permission.class)
                : dsl.selectFrom(UserPermissions.USER_PERMISSIONS)
                        .where(UserPermissions.USER_PERMISSIONS.USER_ID.eq(r.getId()))
                        .fetchOptional()
                        .map(this::extractPermissions)
                        .orElseGet(preset::defaultPermissions);
        return new UserSummary(
                r.getId(),
                r.getUsername(),
                r.getDisplayName(),
                r.getEmail(),
                preset,
                r.getIsActive() == 1,
                r.getIsLocked() == 1,
                r.getMustChangePassword() == 1,
                r.getProvisioningMethod(),
                r.getLocale(),
                r.getTheme(),
                r.getThemeAccent(),
                r.getOledDark() == 1,
                r.getUiFont(),
                perms,
                r.getLastSeenAt(),
                r.getCreatedAt()
        );
    }

    private Set<Permission> extractPermissions(UserPermissionsRecord r) {
        EnumSet<Permission> set = EnumSet.noneOf(Permission.class);
        if (r.getIsAdmin() == 1) set.add(Permission.IS_ADMIN);
        if (r.getCanRead() == 1) set.add(Permission.CAN_READ);
        if (r.getCanListen() == 1) set.add(Permission.CAN_LISTEN);
        if (r.getCanDownload() == 1) set.add(Permission.CAN_DOWNLOAD);
        if (r.getCanSendEmail() == 1) set.add(Permission.CAN_SEND_EMAIL);
        if (r.getCanSharePublic() == 1) set.add(Permission.CAN_SHARE_PUBLIC);
        if (r.getCanCreateRss() == 1) set.add(Permission.CAN_CREATE_RSS);
        if (r.getCanUpload() == 1) set.add(Permission.CAN_UPLOAD);
        if (r.getCanEditMetadata() == 1) set.add(Permission.CAN_EDIT_METADATA);
        if (r.getCanBulkEdit() == 1) set.add(Permission.CAN_BULK_EDIT);
        if (r.getCanDeleteBook() == 1) set.add(Permission.CAN_DELETE_BOOK);
        if (r.getCanManageLibrary() == 1) set.add(Permission.CAN_MANAGE_LIBRARY);
        if (r.getCanAccessDrop() == 1) set.add(Permission.CAN_ACCESS_DROP);
        if (r.getCanOrganizeFiles() == 1) set.add(Permission.CAN_ORGANIZE_FILES);
        if (r.getCanRunTools() == 1) set.add(Permission.CAN_RUN_TOOLS);
        if (r.getCanManagePublicShelves() == 1) set.add(Permission.CAN_MANAGE_PUBLIC_SHELVES);
        if (r.getCanRequest() == 1) set.add(Permission.CAN_REQUEST);
        if (r.getCanAutoApproveRequest() == 1) set.add(Permission.CAN_AUTO_APPROVE_REQUEST);
        if (r.getCanManageRequests() == 1) set.add(Permission.CAN_MANAGE_REQUESTS);
        if (r.getCanManageAcquisition() == 1) set.add(Permission.CAN_MANAGE_ACQUISITION);
        if (r.getCanSyncKobo() == 1) set.add(Permission.CAN_SYNC_KOBO);
        if (r.getCanSyncKoreader() == 1) set.add(Permission.CAN_SYNC_KOREADER);
        if (r.getCanAccessOpds() == 1) set.add(Permission.CAN_ACCESS_OPDS);
        if (r.getCanAccessKomga() == 1) set.add(Permission.CAN_ACCESS_KOMGA);
        if (r.getCanViewOwnStats() == 1) set.add(Permission.CAN_VIEW_OWN_STATS);
        if (r.getCanViewLibraryStats() == 1) set.add(Permission.CAN_VIEW_LIBRARY_STATS);
        if (r.getCanManageFontsIcons() == 1) set.add(Permission.CAN_MANAGE_FONTS_ICONS);
        if (r.getCanAccessTasks() == 1) set.add(Permission.CAN_ACCESS_TASKS);
        if (r.getCanManageMetadataConfig() == 1) set.add(Permission.CAN_MANAGE_METADATA_CONFIG);
        if (r.getCanManageGlobalSettings() == 1) set.add(Permission.CAN_MANAGE_GLOBAL_SETTINGS);
        return set;
    }

    private int flag(Set<Permission> perms, Permission p) {
        return perms.contains(p) ? 1 : 0;
    }

    private void validateUsername(String username) {
        if (username == null || username.trim().length() < 2 || username.trim().length() > 64) {
            throw new IllegalArgumentException("Username must be between 2 and 64 characters");
        }
        if (!username.trim().matches("^[a-zA-Z0-9._-]+$")) {
            throw new IllegalArgumentException("Username may only contain letters, digits, '.', '_' and '-'");
        }
    }

    private void validatePasswordPolicy(String password) {
        if (password == null || password.length() < 8 || password.length() > 128) {
            throw new IllegalArgumentException("Password must be between 8 and 128 characters");
        }
    }

    private String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
