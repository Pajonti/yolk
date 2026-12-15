package eu.pajonti.yolk.security;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

public final class AuthContext {

    private AuthContext() {}

    public static Optional<YolkPrincipal> current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof YolkPrincipal yp) {
            return Optional.of(yp);
        }
        return Optional.empty();
    }

    public static YolkPrincipal requireAuthenticated() {
        return current().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required"));
    }

    public static YolkPrincipal requireAdmin() {
        YolkPrincipal yp = requireAuthenticated();
        if (!yp.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator privileges required");
        }
        return yp;
    }

    public static YolkPrincipal requirePermission(Permission permission) {
        YolkPrincipal yp = requireAuthenticated();
        if (!yp.has(permission)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing permission: " + permission.name());
        }
        return yp;
    }
}
