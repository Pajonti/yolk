package eu.pajonti.yolk.security;

import java.util.EnumSet;
import java.util.Set;

public record YolkPrincipal(
        String userId,
        String username,
        String displayName,
        String email,
        RolePreset rolePreset,
        Set<Permission> permissions,
        String sessionId,
        int sessionEpoch,
        AuthSource authSource
) {
    public enum AuthSource {
        COOKIE,
        API_KEY,
        PROXY,
        LOCAL_BYPASS,
        GUEST
    }

    public boolean isRoot() {
        return rolePreset == RolePreset.ROOT;
    }

    public boolean isAdmin() {
        return rolePreset == RolePreset.ROOT
                || rolePreset == RolePreset.ADMIN
                || permissions.contains(Permission.IS_ADMIN);
    }

    public boolean has(Permission permission) {
        return isAdmin() || permissions.contains(permission);
    }

    public boolean isRequesterOnly() {
        return rolePreset == RolePreset.REQUESTER && !isAdmin();
    }

    public static YolkPrincipal copyOf(
            String userId,
            String username,
            String displayName,
            String email,
            RolePreset rolePreset,
            Set<Permission> permissions,
            String sessionId,
            int sessionEpoch,
            AuthSource authSource
    ) {
        EnumSet<Permission> copy = permissions.isEmpty()
                ? EnumSet.noneOf(Permission.class)
                : EnumSet.copyOf(permissions);
        return new YolkPrincipal(userId, username, displayName, email, rolePreset, Set.copyOf(copy), sessionId, sessionEpoch, authSource);
    }
}
