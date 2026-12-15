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
            "/account",
            "/account/{*rest}",
            "/admin",
            "/admin/{*rest}"
    })
    public String forwardSpa() {
        return "forward:/index.html";
    }
}
