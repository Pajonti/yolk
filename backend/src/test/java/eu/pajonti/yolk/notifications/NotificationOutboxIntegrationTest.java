package eu.pajonti.yolk.notifications;

import com.sun.net.httpserver.HttpServer;
import eu.pajonti.yolk.ops.SettingsRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class NotificationOutboxIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempRoot.resolve("config").toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    private NotificationOutboxService outboxService;

    @Autowired
    private NotificationTemplateRenderer renderer;

    @Autowired
    private SettingsRegistry settingsRegistry;

    @Test
    void sanitizesMentionsDeliversWebhookNtfyAppriseBlocksSsrfAndAutoDisablesOnRepeatedFailure() throws Exception {
        // 1. Anti-mention sanitizer
        String rendered = renderer.render(
                "Grabbed {{title}} by {{author}}",
                Map.of("title", "Alert @everyone <!channel> <https://evil.test|Click Here>", "author", "Bob @here")
        );
        assertThat(rendered).doesNotContain("@everyone");
        assertThat(rendered).doesNotContain("<!channel>");
        assertThat(rendered).doesNotContain("<https://evil.test|Click Here>");
        assertThat(rendered).contains("Click Here (https://evil.test)");

        // 2. Cloud metadata SSRF strictly blocked
        assertThatThrownBy(() -> outboxService.createChannel(new NotificationOutboxService.UpsertChannelInput(
                "Evil Metadata", "WEBHOOK", "http://169.254.169.254/latest/meta-data/", null, null, null, null, true
        ))).isInstanceOf(ResponseStatusException.class);

        // 3. Spin up local mock receiver for Webhook, ntfy, Apprise and failing endpoint
        List<String> webhookBodies = new CopyOnWriteArrayList<>();
        List<String> webhookSigs = new CopyOnWriteArrayList<>();
        List<String> ntfyTitles = new CopyOnWriteArrayList<>();
        List<String> appriseBodies = new CopyOnWriteArrayList<>();
        AtomicInteger failHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/webhook", ex -> {
                webhookSigs.add(ex.getRequestHeaders().getFirst("X-Yolk-Signature"));
                webhookBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                ex.sendResponseHeaders(200, 0);
                ex.close();
            });
            server.createContext("/ntfy/yolk", ex -> {
                ntfyTitles.add(ex.getRequestHeaders().getFirst("Title"));
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(200, 0);
                ex.close();
            });
            server.createContext("/apprise", ex -> {
                appriseBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                ex.sendResponseHeaders(200, 0);
                ex.close();
            });
            server.createContext("/fail", ex -> {
                failHits.incrementAndGet();
                ex.getRequestBody().readAllBytes();
                ex.sendResponseHeaders(503, 0);
                ex.close();
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            var wh = outboxService.createChannel(new NotificationOutboxService.UpsertChannelInput(
                    "Mock Webhook", "WEBHOOK", base + "/webhook", "my-hmac-secret",
                    Map.of("X-Custom", "1"), Map.of(), List.of("BOOK_IMPORTED"), true
            ));
            var ntfy = outboxService.createChannel(new NotificationOutboxService.UpsertChannelInput(
                    "Mock ntfy", "NTFY", base + "/ntfy/yolk", "tok-123",
                    Map.of(), Map.of(), List.of("BOOK_IMPORTED"), true
            ));
            var apprise = outboxService.createChannel(new NotificationOutboxService.UpsertChannelInput(
                    "Mock Apprise", "APPRISE", base + "/apprise", "discord://id/tok",
                    Map.of(), Map.of(), List.of("BOOK_IMPORTED"), true
            ));

            int queued = outboxService.enqueue(
                    NotificationEventType.BOOK_IMPORTED,
                    "Importé : {{title}}",
                    "Livre {{title}} prêt (@everyone).",
                    Map.of("title", "Dune")
            );
            assertThat(queued).isEqualTo(3);

            int processed = outboxService.processDueDeliveries();
            assertThat(processed).isEqualTo(3);
            assertThat(webhookBodies).hasSize(1);
            assertThat(webhookBodies.getFirst()).contains("Dune").doesNotContain("@everyone");
            assertThat(webhookSigs.getFirst()).startsWith("sha256=");
            assertThat(ntfyTitles).hasSize(1);
            String ntfyTitle = ntfyTitles.getFirst();
            assertThat(ntfyTitle).startsWith("=?UTF-8?B?").endsWith("?=");
            String decodedNtfyTitle = new String(
                    java.util.Base64.getDecoder().decode(ntfyTitle.substring("=?UTF-8?B?".length(), ntfyTitle.length() - 2)),
                    StandardCharsets.UTF_8
            );
            assertThat(decodedNtfyTitle).isEqualTo("Importé : Dune");
            assertThat(appriseBodies.getFirst()).contains("\"urls\":\"discord://id/tok\"").contains("\"type\":\"success\"");

            // 4. Test auto-disable after 2 consecutive failures
            settingsRegistry.updateBatch(Map.of("notifications.auto_disable_after_failures", "2"), "test");
            var badCh = outboxService.createChannel(new NotificationOutboxService.UpsertChannelInput(
                    "Failing Hook", "WEBHOOK", base + "/fail", null, Map.of(), Map.of(), List.of("DOWNLOAD_FAILED"), true
            ));
            var d1 = outboxService.enqueueTestForChannel(badCh.id());
            assertThat(d1.status()).isEqualTo("DEAD");
            assertThat(d1.httpStatus()).isEqualTo(503);

            var d2 = outboxService.enqueueTestForChannel(badCh.id());
            assertThat(d2.status()).isEqualTo("DEAD");
            assertThat(failHits.get()).isEqualTo(2);

            var reloaded = outboxService.listChannels().stream()
                    .filter(c -> c.id().equals(badCh.id())).findFirst().orElseThrow();
            assertThat(reloaded.enabled()).isFalse();
            assertThat(reloaded.consecutiveFailures()).isEqualTo(2);
            assertThat(wh.hasAuthSecret()).isTrue();
            assertThat(ntfy.channelType()).isEqualTo("NTFY");
            assertThat(apprise.channelType()).isEqualTo("APPRISE");
        } finally {
            server.stop(0);
        }
    }
}
