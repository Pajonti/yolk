package eu.pajonti.yolk.notifications;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders {{variable}} notification templates and applies strict anti-mention sanitization
 * neutralizing @everyone, @here, Slack <!channel>/<!here>/<!everyone>, Discord role pings
 * and forged <url|label> links (REQ-14-03).
 */
@Component
public class NotificationTemplateRenderer {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.-]+)\\s*}}");
    private static final Pattern SLACK_MENTION = Pattern.compile("<!(channel|here|everyone|subteam\\^[^>]+)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SLACK_FORGED_LINK = Pattern.compile("<(https?://[^|>\\s]+)\\|([^>]+)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISCORD_MENTION = Pattern.compile("@(everyone|here)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISCORD_ROLE_USER = Pattern.compile("<@([!&]?\\d+)>");

    public String render(String template, Map<String, Object> variables) {
        if (template == null || template.isBlank()) {
            return "";
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            Object val = variables == null ? null : variables.get(key);
            String replacement = val == null ? "" : sanitize(String.valueOf(val));
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sanitize(sb.toString());
    }

    public String sanitize(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = input.replace("\r", "");
        out = SLACK_FORGED_LINK.matcher(out).replaceAll("$2 ($1)");
        out = SLACK_MENTION.matcher(out).replaceAll("[\u200B$1]");
        out = DISCORD_MENTION.matcher(out).replaceAll("@\u200B$1");
        out = DISCORD_ROLE_USER.matcher(out).replaceAll("@\u200B$1");
        return out;
    }
}
