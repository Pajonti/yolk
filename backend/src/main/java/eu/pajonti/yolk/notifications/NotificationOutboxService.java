package eu.pajonti.yolk.notifications;

import eu.pajonti.yolk.jooq.tables.NotificationChannels;
import eu.pajonti.yolk.jooq.tables.NotificationDeliveries;
import eu.pajonti.yolk.jooq.tables.records.NotificationChannelsRecord;
import eu.pajonti.yolk.jooq.tables.records.NotificationDeliveriesRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.SsrfGuard;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persistent SQLite Outbox Notification Engine (REQ-14-03):
 * - Enqueues notifications transactionally in notification_deliveries.
 * - Dispatches asynchronously with exponential backoff, per-delivery SSRF revalidation,
 *   anti-mention sanitization and auto-disable after N consecutive failures.
 * - Supports WEBHOOK, NTFY, APPRISE and SMTP channels.
 */
@Service
public class NotificationOutboxService {

    private static final Logger log = LoggerFactory.getLogger(NotificationOutboxService.class);
    private static final Set<String> VALID_TYPES = Set.of("WEBHOOK", "NTFY", "APPRISE", "SMTP");
    private static final long[] BACKOFF_SECONDS = {30L, 120L, 600L, 1800L, 7200L};

    public record ChannelView(
            String id,
            String name,
            String channelType,
            String targetPreview,
            boolean hasAuthSecret,
            Map<String, String> headers,
            Map<String, String> templates,
            List<String> events,
            boolean enabled,
            int consecutiveFailures,
            String lastError,
            String lastSentAt,
            String createdAt
    ) {}

    public record UpsertChannelInput(
            String name,
            String channelType,
            String targetUrl,
            String authSecret,
            Map<String, String> headers,
            Map<String, String> templates,
            List<String> events,
            Boolean enabled
    ) {}

    public record DeliveryView(
            String id,
            String channelId,
            String channelName,
            String eventType,
            String status,
            int attemptCount,
            int maxAttempts,
            String nextAttemptAt,
            Integer httpStatus,
            String lastError,
            String createdAt,
            String sentAt
    ) {}

    private final DSLContext writeDsl;
    private final DSLContext readDsl;
    private final SecretCryptoService crypto;
    private final SsrfGuard ssrfGuard;
    private final SettingsRegistry settingsRegistry;
    private final NotificationTemplateRenderer renderer;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public NotificationOutboxService(
            @Qualifier("writeDsl") DSLContext writeDsl,
            @Qualifier("readDsl") DSLContext readDsl,
            SecretCryptoService crypto,
            SsrfGuard ssrfGuard,
            SettingsRegistry settingsRegistry,
            NotificationTemplateRenderer renderer,
            ObjectMapper objectMapper
    ) {
        this.writeDsl = writeDsl;
        this.readDsl = readDsl;
        this.crypto = crypto;
        this.ssrfGuard = ssrfGuard;
        this.settingsRegistry = settingsRegistry;
        this.renderer = renderer;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public List<ChannelView> listChannels() {
        return readDsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .orderBy(NotificationChannels.NOTIFICATION_CHANNELS.NAME.asc())
                .fetch(this::toChannelView);
    }

    @Transactional
    public ChannelView createChannel(UpsertChannelInput input) {
        if (input == null || input.name() == null || input.name().isBlank() || input.targetUrl() == null || input.targetUrl().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Channel name and targetUrl are required");
        }
        String type = normalizeType(input.channelType());
        validateTarget(type, input.targetUrl().trim());

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(NotificationChannels.NOTIFICATION_CHANNELS)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.ID, id)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.NAME, input.name().trim())
                .set(NotificationChannels.NOTIFICATION_CHANNELS.CHANNEL_TYPE, type)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.TARGET_URL_ENC, crypto.encrypt(input.targetUrl().trim()))
                .set(NotificationChannels.NOTIFICATION_CHANNELS.AUTH_SECRET_ENC,
                        input.authSecret() != null && !input.authSecret().isBlank() ? crypto.encrypt(input.authSecret()) : null)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.HEADERS_JSON, writeJson(input.headers() == null ? Map.of() : input.headers()))
                .set(NotificationChannels.NOTIFICATION_CHANNELS.TEMPLATE_JSON, writeJson(input.templates() == null ? Map.of() : input.templates()))
                .set(NotificationChannels.NOTIFICATION_CHANNELS.EVENTS_JSON,
                        writeJson(input.events() == null || input.events().isEmpty()
                                ? List.of("GRABBED", "BOOK_IMPORTED", "BOOK_UPGRADED", "DOWNLOAD_FAILED", "REQUEST_CREATED", "REQUEST_RESOLVED")
                                : input.events()))
                .set(NotificationChannels.NOTIFICATION_CHANNELS.ENABLED, input.enabled() == null || input.enabled() ? 1 : 0)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.CONSECUTIVE_FAILURES, 0)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.CREATED_AT, now)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.UPDATED_AT, now)
                .execute();

        return toChannelView(writeDsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public ChannelView updateChannel(String id, UpsertChannelInput input) {
        NotificationChannelsRecord rec = writeDsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification channel not found");

        String type = input.channelType() != null && !input.channelType().isBlank()
                ? normalizeType(input.channelType()) : rec.getChannelType();
        var upd = writeDsl.update(NotificationChannels.NOTIFICATION_CHANNELS)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.CHANNEL_TYPE, type)
                .set(NotificationChannels.NOTIFICATION_CHANNELS.UPDATED_AT, Instant.now().toString());
        if (input.name() != null && !input.name().isBlank()) {
            upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.NAME, input.name().trim());
        }
        if (input.targetUrl() != null && !input.targetUrl().isBlank()) {
            validateTarget(type, input.targetUrl().trim());
            upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.TARGET_URL_ENC, crypto.encrypt(input.targetUrl().trim()));
        }
        if (input.authSecret() != null && !input.authSecret().isBlank()) {
            upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.AUTH_SECRET_ENC, crypto.encrypt(input.authSecret()));
        }
        if (input.headers() != null) upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.HEADERS_JSON, writeJson(input.headers()));
        if (input.templates() != null) upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.TEMPLATE_JSON, writeJson(input.templates()));
        if (input.events() != null) upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.EVENTS_JSON, writeJson(input.events()));
        if (input.enabled() != null) {
            upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.ENABLED, input.enabled() ? 1 : 0);
            if (input.enabled()) {
                upd = upd.set(NotificationChannels.NOTIFICATION_CHANNELS.CONSECUTIVE_FAILURES, 0);
            }
        }
        upd.where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(id)).execute();

        return toChannelView(writeDsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteChannel(String id) {
        int deleted = writeDsl.deleteFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(id)).execute();
        if (deleted == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification channel not found");
    }

    @Transactional
    public int enqueue(NotificationEventType event, String title, String body, Map<String, Object> variables) {
        return enqueueOn(writeDsl, event, title, body, variables);
    }

    /**
     * Transactional outbox insertion matching all enabled channels subscribed to this event.
     */
    public int enqueueOn(DSLContext dsl, NotificationEventType event, String title, String body, Map<String, Object> variables) {
        List<NotificationChannelsRecord> channels = dsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .where(NotificationChannels.NOTIFICATION_CHANNELS.ENABLED.eq(1))
                .fetch();
        int maxRetries = settingsRegistry.getInt("notifications.max_retries");
        String now = Instant.now().toString();
        int queued = 0;

        for (NotificationChannelsRecord ch : channels) {
            List<String> subscribed = readStringList(ch.getEventsJson());
            if (event != NotificationEventType.TEST && !subscribed.contains(event.name()) && !subscribed.contains("*")) {
                continue;
            }
            insertDeliveryOn(dsl, ch, event, title, body, variables, maxRetries, now);
            queued++;
        }
        return queued;
    }

    @Transactional
    public DeliveryView enqueueTestForChannel(String channelId) {
        NotificationChannelsRecord ch = writeDsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(channelId)).fetchOne();
        if (ch == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification channel not found");

        String now = Instant.now().toString();
        String deliveryId = insertDeliveryOn(
                writeDsl, ch, NotificationEventType.TEST,
                "Test Yolk Notifications",
                "Canal {{channel}} opérationnel sur {{instance}}.",
                Map.of("channel", ch.getName(), "instance", settingsRegistry.getString("instance.name")),
                1, now
        );
        // Dispatch synchronously inside test endpoint after insert or return queued
        attemptSingleDeliveryOn(writeDsl, writeDsl.selectFrom(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID.eq(deliveryId)).fetchOne(), ch);
        NotificationDeliveriesRecord finalRec = writeDsl.selectFrom(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID.eq(deliveryId)).fetchOne();
        return toDeliveryView(finalRec, ch.getName());
    }

    public List<DeliveryView> listDeliveries(String channelId, int limit) {
        int cap = Math.clamp(limit <= 0 ? 50 : limit, 1, 200);
        var q = readDsl.select(NotificationDeliveries.NOTIFICATION_DELIVERIES.fields())
                .select(NotificationChannels.NOTIFICATION_CHANNELS.NAME)
                .from(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                .join(NotificationChannels.NOTIFICATION_CHANNELS)
                .on(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(NotificationDeliveries.NOTIFICATION_DELIVERIES.CHANNEL_ID));
        var cond = channelId != null && !channelId.isBlank()
                ? NotificationDeliveries.NOTIFICATION_DELIVERIES.CHANNEL_ID.eq(channelId)
                : org.jooq.impl.DSL.trueCondition();
        return q.where(cond)
                .orderBy(NotificationDeliveries.NOTIFICATION_DELIVERIES.CREATED_AT.desc())
                .limit(cap)
                .fetch(r -> new DeliveryView(
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.CHANNEL_ID),
                        r.get(NotificationChannels.NOTIFICATION_CHANNELS.NAME),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.EVENT_TYPE),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.ATTEMPT_COUNT),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.MAX_ATTEMPTS),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.NEXT_ATTEMPT_AT),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.HTTP_STATUS),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.LAST_ERROR),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.CREATED_AT),
                        r.get(NotificationDeliveries.NOTIFICATION_DELIVERIES.SENT_AT)
                ));
    }

    @Transactional
    public void retryDelivery(String deliveryId) {
        int updated = writeDsl.update(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS, "PENDING")
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.NEXT_ATTEMPT_AT, Instant.now().toString())
                .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID.eq(deliveryId))
                .execute();
        if (updated == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Delivery not found");
    }

    @Scheduled(fixedDelay = 10_000L, initialDelay = 15_000L)
    public void scheduledDrain() {
        processDueDeliveries();
    }

    public int processDueDeliveries() {
        if (!draining.compareAndSet(false, true)) {
            return 0;
        }
        try {
            String now = Instant.now().toString();
            List<NotificationDeliveriesRecord> due = readDsl.selectFrom(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                    .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS.in("PENDING", "FAILED")
                            .and(NotificationDeliveries.NOTIFICATION_DELIVERIES.NEXT_ATTEMPT_AT.le(now)))
                    .orderBy(NotificationDeliveries.NOTIFICATION_DELIVERIES.NEXT_ATTEMPT_AT.asc())
                    .limit(25)
                    .fetch();
            int processed = 0;
            for (NotificationDeliveriesRecord del : due) {
                NotificationChannelsRecord ch = readDsl.selectFrom(NotificationChannels.NOTIFICATION_CHANNELS)
                        .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(del.getChannelId()))
                        .fetchOne();
                if (ch == null) continue;
                attemptSingleDeliveryOn(writeDsl, del, ch);
                processed++;
            }
            return processed;
        } finally {
            draining.set(false);
        }
    }

    private void attemptSingleDeliveryOn(DSLContext dsl, NotificationDeliveriesRecord del, NotificationChannelsRecord ch) {
        int attempt = del.getAttemptCount() + 1;
        String now = Instant.now().toString();
        dsl.update(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS, "SENDING")
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.ATTEMPT_COUNT, attempt)
                .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID.eq(del.getId()))
                .execute();

        try {
            String target = crypto.decrypt(ch.getTargetUrlEnc());
            String authSecret = ch.getAuthSecretEnc() != null ? crypto.decrypt(ch.getAuthSecretEnc()) : null;
            Map<String, Object> payload = readMap(del.getPayloadJson());
            String title = String.valueOf(payload.getOrDefault("title", "Yolk"));
            String body = String.valueOf(payload.getOrDefault("body", ""));
            Map<String, String> headers = readStringMap(ch.getHeadersJson());

            Integer httpStatus = switch (ch.getChannelType()) {
                case "WEBHOOK" -> dispatchWebhook(target, authSecret, headers, del.getPayloadJson());
                case "NTFY" -> dispatchNtfy(target, authSecret, headers, title, body, del.getEventType());
                case "APPRISE" -> dispatchApprise(target, authSecret, headers, title, body, del.getEventType());
                case "SMTP" -> {
                    dispatchSmtp(target, title, body);
                    yield 250;
                }
                default -> throw new IllegalStateException("Unsupported channel type: " + ch.getChannelType());
            };

            dsl.update(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS, "SENT")
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.HTTP_STATUS, httpStatus)
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.LAST_ERROR, (String) null)
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.SENT_AT, now)
                    .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID.eq(del.getId()))
                    .execute();

            dsl.update(NotificationChannels.NOTIFICATION_CHANNELS)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.CONSECUTIVE_FAILURES, 0)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.LAST_ERROR, (String) null)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.LAST_SENT_AT, now)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.UPDATED_AT, now)
                    .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(ch.getId()))
                    .execute();
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (msg.length() > 500) msg = msg.substring(0, 500);

            boolean dead = attempt >= del.getMaxAttempts();
            long delaySec = BACKOFF_SECONDS[Math.min(attempt - 1, BACKOFF_SECONDS.length - 1)];
            String nextAt = Instant.now().plusSeconds(delaySec).toString();
            Integer statusCode = (e instanceof DeliveryHttpException dhe) ? dhe.statusCode : null;

            dsl.update(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS, dead ? "DEAD" : "FAILED")
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.HTTP_STATUS, statusCode)
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.LAST_ERROR, msg)
                    .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.NEXT_ATTEMPT_AT, nextAt)
                    .where(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID.eq(del.getId()))
                    .execute();

            int newFailures = ch.getConsecutiveFailures() + 1;
            int disableThreshold = settingsRegistry.getInt("notifications.auto_disable_after_failures");
            boolean autoDisable = newFailures >= disableThreshold;
            dsl.update(NotificationChannels.NOTIFICATION_CHANNELS)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.CONSECUTIVE_FAILURES, newFailures)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.LAST_ERROR, msg)
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.ENABLED, autoDisable ? 0 : ch.getEnabled())
                    .set(NotificationChannels.NOTIFICATION_CHANNELS.UPDATED_AT, now)
                    .where(NotificationChannels.NOTIFICATION_CHANNELS.ID.eq(ch.getId()))
                    .execute();
            if (autoDisable) {
                log.warn("Auto-disabled notification channel '{}' after {} consecutive failures", ch.getName(), newFailures);
            }
        }
    }

    private int dispatchWebhook(String url, String secret, Map<String, String> customHeaders, String jsonPayload) throws Exception {
        URI uri = URI.create(url);
        ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json")
                .header("User-Agent", "Yolk-Notifier/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8));
        if (secret != null && !secret.isBlank()) {
            req.header("X-Yolk-Signature", "sha256=" + hmacSha256(secret, jsonPayload));
        }
        customHeaders.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null) req.header(k, v);
        });
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new DeliveryHttpException(resp.statusCode(), "Webhook HTTP " + resp.statusCode());
        }
        return resp.statusCode();
    }

    private int dispatchNtfy(String url, String secret, Map<String, String> customHeaders, String title, String body, String eventType) throws Exception {
        URI uri = URI.create(url);
        ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);
        String cleanTitle = title.replaceAll("[\\r\\n]", " ");
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(12))
                .header("Title", encodeRfc2047IfNonAscii(cleanTitle))
                .header("Tags", "books," + eventType.toLowerCase(Locale.ROOT))
                .header("Priority", eventType.contains("FAILED") || eventType.contains("ALERT") ? "high" : "default")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (secret != null && !secret.isBlank()) {
            req.header("Authorization", secret.startsWith("Basic ") || secret.startsWith("Bearer ") ? secret : "Bearer " + secret);
        }
        customHeaders.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null) req.header(k, v);
        });
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new DeliveryHttpException(resp.statusCode(), "ntfy HTTP " + resp.statusCode());
        }
        return resp.statusCode();
    }

    private int dispatchApprise(String targetSpec, String appriseServiceUrls, Map<String, String> customHeaders, String title, String body, String eventType) throws Exception {
        URI uri = URI.create(targetSpec);
        ssrfGuard.validateUri(uri, SsrfGuard.Policy.SERVICE);

        // Respect Apprise reserved keys (urls, title, body, type, format) strictly
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("body", body);
        payload.put("type", eventType.contains("FAILED") || eventType.contains("ALERT") ? "failure"
                : eventType.contains("IMPORTED") || eventType.contains("COMPLETED") ? "success" : "info");
        payload.put("format", "text");
        if (appriseServiceUrls != null && !appriseServiceUrls.isBlank()) {
            payload.put("urls", appriseServiceUrls.trim());
        }

        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(payload), StandardCharsets.UTF_8));
        customHeaders.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null) req.header(k, v);
        });
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new DeliveryHttpException(resp.statusCode(), "Apprise HTTP " + resp.statusCode());
        }
        return resp.statusCode();
    }

    private void dispatchSmtp(String recipients, String title, String body) {
        String host = settingsRegistry.getString("smtp.host");
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("SMTP host is not configured in system settings");
        }
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(host.trim());
        sender.setPort(settingsRegistry.getInt("smtp.port"));
        String user = settingsRegistry.getString("smtp.username");
        String pass = settingsRegistry.getString("smtp.password");
        if (user != null && !user.isBlank()) {
            sender.setUsername(user);
            sender.setPassword(pass);
        }
        Properties props = sender.getJavaMailProperties();
        props.put("mail.smtp.auth", user != null && !user.isBlank());
        props.put("mail.smtp.starttls.enable", settingsRegistry.getBoolean("smtp.starttls"));
        props.put("mail.smtp.ssl.enable", settingsRegistry.getBoolean("smtp.ssl"));
        props.put("mail.smtp.connectiontimeout", "8000");
        props.put("mail.smtp.timeout", "10000");

        SimpleMailMessage msg = new SimpleMailMessage();
        msg.setFrom(settingsRegistry.getString("smtp.from"));
        msg.setTo(recipients.split("[,;\\s]+"));
        msg.setSubject(title);
        msg.setText(body);
        sender.send(msg);
    }

    private String insertDeliveryOn(
            DSLContext dsl,
            NotificationChannelsRecord ch,
            NotificationEventType event,
            String rawTitle,
            String rawBody,
            Map<String, Object> variables,
            int maxAttempts,
            String now
    ) {
        Map<String, String> templates = readStringMap(ch.getTemplateJson());
        String tplTitle = templates.getOrDefault(event.name() + ".title", templates.getOrDefault("default.title", rawTitle));
        String tplBody = templates.getOrDefault(event.name() + ".body", templates.getOrDefault("default.body", rawBody));

        String renderedTitle = renderer.render(tplTitle, variables);
        String renderedBody = renderer.render(tplBody, variables);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event", event.name());
        envelope.put("title", renderedTitle);
        envelope.put("body", renderedBody);
        envelope.put("timestamp", now);
        envelope.put("variables", variables == null ? Map.of() : variables);

        String id = UUID.randomUUID().toString();
        dsl.insertInto(NotificationDeliveries.NOTIFICATION_DELIVERIES)
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.ID, id)
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.CHANNEL_ID, ch.getId())
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.EVENT_TYPE, event.name())
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.PAYLOAD_JSON, writeJson(envelope))
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.STATUS, "PENDING")
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.ATTEMPT_COUNT, 0)
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.MAX_ATTEMPTS, Math.max(1, maxAttempts))
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.NEXT_ATTEMPT_AT, now)
                .set(NotificationDeliveries.NOTIFICATION_DELIVERIES.CREATED_AT, now)
                .execute();
        return id;
    }

    private void validateTarget(String type, String target) {
        if ("SMTP".equals(type)) {
            if (!target.contains("@")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SMTP channel target must be a valid recipient email");
            }
            return;
        }
        try {
            ssrfGuard.validateUri(URI.create(target), SsrfGuard.Policy.SERVICE);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or blocked notification URL: " + e.getMessage());
        }
    }

    private String normalizeType(String raw) {
        String t = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_TYPES.contains(t)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported channelType: " + t);
        }
        return t;
    }

    private ChannelView toChannelView(NotificationChannelsRecord r) {
        String preview = "";
        try {
            String plain = crypto.decrypt(r.getTargetUrlEnc());
            if ("SMTP".equals(r.getChannelType())) {
                preview = plain;
            } else {
                URI u = URI.create(plain);
                preview = u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + (u.getPath() != null ? u.getPath() : "");
            }
        } catch (Exception ignored) {
            preview = "(encrypted)";
        }
        return new ChannelView(
                r.getId(), r.getName(), r.getChannelType(), preview,
                r.getAuthSecretEnc() != null && !r.getAuthSecretEnc().isBlank(),
                readStringMap(r.getHeadersJson()), readStringMap(r.getTemplateJson()),
                readStringList(r.getEventsJson()), r.getEnabled() == 1,
                r.getConsecutiveFailures(), r.getLastError(), r.getLastSentAt(), r.getCreatedAt()
        );
    }

    private DeliveryView toDeliveryView(NotificationDeliveriesRecord r, String channelName) {
        return new DeliveryView(
                r.getId(), r.getChannelId(), channelName, r.getEventType(), r.getStatus(),
                r.getAttemptCount(), r.getMaxAttempts(), r.getNextAttemptAt(),
                r.getHttpStatus(), r.getLastError(), r.getCreatedAt(), r.getSentAt()
        );
    }

    private static String encodeRfc2047IfNonAscii(String value) {
        boolean ascii = true;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                ascii = false;
                break;
            }
        }
        if (ascii) return value;
        return "=?UTF-8?B?" + java.util.Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    private static String hmacSha256(String secret, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    private Map<String, Object> readMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Map<String, String> readStringMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<String> readStringList(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String writeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static final class DeliveryHttpException extends RuntimeException {
        final int statusCode;
        DeliveryHttpException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }
}
