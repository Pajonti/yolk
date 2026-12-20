package eu.pajonti.yolk.shared;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Forwards Vue Router client-side routes to index.html while never swallowing API, protocol or asset paths.
 */
@Controller
public class SpaForwardController {

    @GetMapping({
            "/",
            "/setup",
            "/login",
            "/catalog",
            "/unshelved",
            "/drop",
            "/notebook",
            "/pdf-reader-frame",
            "/libraries/{*rest}",
            "/works/{*rest}",
            "/series",
            "/series/{*rest}",
            "/authors",
            "/authors/{*rest}",
            "/shelves/{*rest}",
            "/magic-shelves",
            "/magic-shelves/{*rest}",
            "/read/{*rest}",
            "/podcasts",
            "/podcasts/{*rest}",
            "/playlists",
            "/protocols",
            "/protocols/{*rest}",
            "/analytics",
            "/analytics/{*rest}",
            "/acquisition",
            "/acquisition/{*rest}",
            "/calendar",
            "/discover",
            "/requests",
            "/account",
            "/account/{*rest}",
            "/admin",
            "/admin/{*rest}"
    })
    public String forwardSpa() {
        return "forward:/index.html";
    }
}
