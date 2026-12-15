package eu.pajonti.yolk.security;

import java.util.EnumSet;
import java.util.Set;

public enum RolePreset {
    ROOT,
    ADMIN,
    USER,
    REQUESTER,
    GUEST;

    public EnumSet<Permission> defaultPermissions() {
        return switch (this) {
            case ROOT, ADMIN -> EnumSet.allOf(Permission.class);
            case USER -> EnumSet.of(
                    Permission.CAN_READ,
                    Permission.CAN_LISTEN,
                    Permission.CAN_DOWNLOAD,
                    Permission.CAN_SEND_EMAIL,
                    Permission.CAN_REQUEST,
                    Permission.CAN_SYNC_KOBO,
                    Permission.CAN_SYNC_KOREADER,
                    Permission.CAN_ACCESS_OPDS,
                    Permission.CAN_ACCESS_KOMGA,
                    Permission.CAN_VIEW_OWN_STATS
            );
            case REQUESTER -> EnumSet.of(
                    Permission.CAN_REQUEST
            );
            case GUEST -> EnumSet.of(
                    Permission.CAN_READ,
                    Permission.CAN_LISTEN
            );
        };
    }

    public static RolePreset parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return USER;
        }
        return RolePreset.valueOf(raw.trim().toUpperCase());
    }

    public boolean isAdminOrRoot() {
        return this == ROOT || this == ADMIN;
    }

    public static Set<String> names() {
        return Set.of("ROOT", "ADMIN", "USER", "REQUESTER", "GUEST");
    }
}
