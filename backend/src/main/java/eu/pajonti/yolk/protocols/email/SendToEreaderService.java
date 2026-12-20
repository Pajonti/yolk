package eu.pajonti.yolk.protocols.email;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ingestion.drop.DropFinalizedEvent;
import eu.pajonti.yolk.jooq.tables.EreaderDevices;
import eu.pajonti.yolk.jooq.tables.MediaFiles;
import eu.pajonti.yolk.jooq.tables.ScheduledAutoSends;
import eu.pajonti.yolk.jooq.tables.records.EmailProvidersRecord;
import eu.pajonti.yolk.jooq.tables.records.EreaderDevicesRecord;
import eu.pajonti.yolk.jooq.tables.records.MediaFilesRecord;
import eu.pajonti.yolk.jooq.tables.records.ScheduledAutoSendsRecord;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.readers.ReaderFileResolver;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.shared.KoReaderPartialMd5;
import eu.pajonti.yolk.users.AuditAction;
import eu.pajonti.yolk.users.AuditService;
import eu.pajonti.yolk.users.UserService;
import jakarta.mail.internet.MimeMessage;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Send-to-eReader Email service (REQ-12-05):
 * - Delivers ebooks via configured SMTP or Gmail XOAUTH2 providers with real MIME attachments.
 * - Auto-converts source format -> device preferred_format via isolated Calibre `ebook-convert` subprocess (Apache-2.0 clean-room).
 * - Enforces attachment size limits, ad-hoc recipient toggle, and CatalogSecurityScope.
 * - Persistent delayed Auto-Send queue (`scheduled_auto_sends`) listening to DropFinalizedEvent (/ingest/<username>/).
 */
@Service
public class SendToEreaderService {

    private static final Logger log = LoggerFactory.getLogger(SendToEreaderService.class);

    public record SendEmailRequest(
            String workId,
            String mediaFileId,
            String deviceId,
            String adhocEmail,
            String providerId,
            String targetFormat,
            String customSubject
    ) {}

    public record SendEmailResult(
            String recipient,
            String subject,
            String fileName,
            String sentFormat,
            boolean convertedWithCalibre,
            long attachmentBytes,
            String sentAt
    ) {}

    public record ScheduledAutoSendView(
            String id,
            String userId,
            String deviceId,
            String workId,
            String mediaFileId,
            String status,
            String sendAfter,
            int attempts,
            String lastError,
            String sentAt,
            String createdAt
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final YolkProperties properties;
    private final SettingsRegistry settingsRegistry;
    private final EmailProviderService providerService;
    private final ReaderFileResolver fileResolver;
    private final UserService userService;
    private final AuditService auditService;

    public SendToEreaderService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            YolkProperties properties,
            SettingsRegistry settingsRegistry,
            EmailProviderService providerService,
            ReaderFileResolver fileResolver,
            UserService userService,
            AuditService auditService
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.properties = properties;
        this.settingsRegistry = settingsRegistry;
        this.providerService = providerService;
        this.fileResolver = fileResolver;
        this.userService = userService;
        this.auditService = auditService;
    }

    public SendEmailResult sendWork(YolkPrincipal principal, SendEmailRequest req) {
        providerService.assertSendAllowed(principal);
        if (req == null || req.workId() == null || req.workId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "workId is required");
        }

        // Resolve destination (registered device OR ad-hoc email)
        String recipient;
        String preferredFormat;
        String subjectOverride;
        String preferredProviderId = req.providerId();

        if (req.deviceId() != null && !req.deviceId().isBlank()) {
            EreaderDevicesRecord dev = providerService.resolveAccessibleDevice(principal, req.deviceId());
            recipient = dev.getEmail();
            preferredFormat = req.targetFormat() != null && !req.targetFormat().isBlank()
                    ? req.targetFormat().trim().toUpperCase(Locale.ROOT) : dev.getPreferredFormat();
            subjectOverride = req.customSubject() != null && !req.customSubject().isBlank()
                    ? req.customSubject().trim() : dev.getCustomSubject();
            if (preferredProviderId == null || preferredProviderId.isBlank()) {
                preferredProviderId = dev.getProviderId();
            }
        } else if (req.adhocEmail() != null && req.adhocEmail().contains("@")) {
            if (!settingsRegistry.getBoolean("email.allow_adhoc_recipient")) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Ad-hoc recipient emails are disabled by administrator");
            }
            recipient = req.adhocEmail().trim();
            preferredFormat = req.targetFormat() != null ? req.targetFormat().trim().toUpperCase(Locale.ROOT) : "";
            subjectOverride = req.customSubject();
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Either deviceId or a valid adhocEmail is required");
        }

        // Resolve readable file with strict CatalogSecurityScope check
        String mfId = req.mediaFileId();
        if (mfId == null || mfId.isBlank()) {
            MediaFilesRecord mf = readDsl.selectFrom(MediaFiles.MEDIA_FILES)
                    .where(MediaFiles.MEDIA_FILES.WORK_ID.eq(req.workId()))
                    .and(MediaFiles.MEDIA_FILES.SLOT.in("EBOOK", "COMIC"))
                    .and(MediaFiles.MEDIA_FILES.IS_MISSING.eq(0))
                    .orderBy(MediaFiles.MEDIA_FILES.ROLE.asc(), MediaFiles.MEDIA_FILES.ADDED_AT.asc())
                    .limit(1)
                    .fetchOne();
            if (mf == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No ebook file attached to this work");
            }
            mfId = mf.getId();
        }
        ReaderFileResolver.ResolvedMediaFile resolved = fileResolver.resolveForRead(principal, mfId);
        Path attachmentPath = resolved.diskPath();
        String sourceFmt = resolved.file().getFileType() == null ? "EPUB" : resolved.file().getFileType().toUpperCase(Locale.ROOT);
        String sentFmt = sourceFmt;
        boolean converted = false;

        // Auto-convert via isolated Calibre ebook-convert CLI if target format differs
        if (settingsRegistry.getBoolean("email.auto_convert_enabled")
                && preferredFormat != null && !preferredFormat.isBlank() && !preferredFormat.equalsIgnoreCase(sourceFmt)) {
            Optional<Path> conv = tryConvertWithCalibre(resolved.file().getId(), attachmentPath, preferredFormat);
            if (conv.isPresent()) {
                attachmentPath = conv.get();
                sentFmt = preferredFormat;
                converted = true;
            }
        }

        long maxMb = 25L;
        long sizeBytes;
        try {
            sizeBytes = Files.size(attachmentPath);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to read attachment size");
        }
        if (sizeBytes > maxMb * 1024L * 1024L) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Attachment exceeds configured limit of " + maxMb + " MB");
        }

        EmailProvidersRecord provider = providerService.resolveProviderForSend(principal, preferredProviderId);
        String subject = (subjectOverride != null && !subjectOverride.isBlank())
                ? subjectOverride : resolved.work().getTitle();
        String attachName = sanitizeFileName(resolved.work().getTitle()) + "." + sentFmt.toLowerCase(Locale.ROOT);

        deliverMimeEmail(provider, recipient, subject, resolved.work().getTitle(), attachmentPath, attachName);

        String now = Instant.now().toString();
        auditService.record(
                AuditAction.EMAIL_SENT_TO_EREADER, "SUCCESS", principal, "work", req.workId(),
                null, null, Map.of("recipient", recipient, "format", sentFmt, "converted", converted)
        );
        return new SendEmailResult(recipient, subject, attachName, sentFmt, converted, sizeBytes, now);
    }

    // -------------------------------------------------------------------------
    // Persistent Delayed Auto-Send Queue (/ingest/<username>/ + manual schedule)
    // -------------------------------------------------------------------------

    @EventListener
    @Transactional
    public void onDropFinalized(DropFinalizedEvent evt) {
        if (evt == null || evt.targetUserId() == null || evt.workId() == null) return;
        List<EreaderDevicesRecord> autoDevices = writeDsl.selectFrom(EreaderDevices.EREADER_DEVICES)
                .where(EreaderDevices.EREADER_DEVICES.USER_ID.eq(evt.targetUserId()))
                .and(EreaderDevices.EREADER_DEVICES.AUTO_SEND_ENABLED.eq(1))
                .fetch();
        if (autoDevices.isEmpty()) return;

        String now = Instant.now().toString();
        for (EreaderDevicesRecord dev : autoDevices) {
            int delayMin = Math.clamp(dev.getAutoSendDelayMinutes() == null ? 5 : dev.getAutoSendDelayMinutes(), 1, 60);
            String sendAfter = Instant.now().plus(delayMin, ChronoUnit.MINUTES).toString();
            writeDsl.insertInto(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID, UUID.randomUUID().toString())
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.USER_ID, evt.targetUserId())
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.DEVICE_ID, dev.getId())
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.WORK_ID, evt.workId())
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS, "PENDING")
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SEND_AFTER, sendAfter)
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ATTEMPTS, 0)
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.CREATED_AT, now)
                    .execute();
        }
    }

    @Transactional
    public ScheduledAutoSendView scheduleAutoSend(YolkPrincipal principal, String deviceId, String workId, Integer delayMinutes) {
        providerService.assertSendAllowed(principal);
        EreaderDevicesRecord dev = providerService.resolveAccessibleDevice(principal, deviceId);
        fileResolver.assertWorkVisible(principal, workId);
        int delay = delayMinutes != null ? Math.clamp(delayMinutes, 0, 60) : Math.clamp(dev.getAutoSendDelayMinutes(), 1, 60);
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        String sendAfter = Instant.now().plus(delay, ChronoUnit.MINUTES).toString();
        writeDsl.insertInto(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID, id)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.USER_ID, principal.userId())
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.DEVICE_ID, dev.getId())
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.WORK_ID, workId)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS, "PENDING")
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SEND_AFTER, sendAfter)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ATTEMPTS, 0)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.CREATED_AT, now)
                .execute();
        return toScheduledView(writeDsl.selectFrom(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID.eq(id)).fetchOne());
    }

    public List<ScheduledAutoSendView> listAutoSends(YolkPrincipal principal) {
        providerService.assertSendAllowed(principal);
        return readDsl.selectFrom(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.USER_ID.eq(principal.userId()))
                .orderBy(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.CREATED_AT.desc())
                .limit(50)
                .fetch(this::toScheduledView);
    }

    @Transactional
    public void cancelAutoSend(YolkPrincipal principal, String id) {
        providerService.assertSendAllowed(principal);
        writeDsl.update(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS, "CANCELLED")
                .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID.eq(id))
                .and(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.USER_ID.eq(principal.userId()))
                .and(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS.eq("PENDING"))
                .execute();
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 15_000)
    public int processDueAutoSends() {
        String now = Instant.now().toString();
        List<ScheduledAutoSendsRecord> due = readDsl.selectFrom(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS.eq("PENDING"))
                .and(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SEND_AFTER.le(now))
                .orderBy(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SEND_AFTER.asc())
                .limit(10)
                .fetch();
        int sentCount = 0;
        for (ScheduledAutoSendsRecord job : due) {
            try {
                var userOpt = userService.findRecordById(job.getUserId());
                if (userOpt.isEmpty()) {
                    markAutoSendFailed(job.getId(), job.getAttempts() + 1, "Target user no longer exists");
                    continue;
                }
                YolkPrincipal p = userService.toPrincipal(userOpt.get(), null, YolkPrincipal.AuthSource.API_KEY);
                sendWork(p, new SendEmailRequest(job.getWorkId(), job.getMediaFileId(), job.getDeviceId(), null, null, null, null));
                writeDsl.update(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                        .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS, "SENT")
                        .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ATTEMPTS, job.getAttempts() + 1)
                        .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SENT_AT, Instant.now().toString())
                        .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.LAST_ERROR, (String) null)
                        .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID.eq(job.getId()))
                        .execute();
                sentCount++;
            } catch (Exception e) {
                log.warn("Delayed Auto-Send {} failed: {}", job.getId(), e.getMessage());
                markAutoSendFailed(job.getId(), job.getAttempts() + 1, e.getMessage());
            }
        }
        return sentCount;
    }

    // -------------------------------------------------------------------------
    // Calibre ebook-convert subprocess & JavaMail MIME Delivery
    // -------------------------------------------------------------------------

    public boolean isCalibreConvertAvailable() {
        try {
            Process p = new ProcessBuilder("ebook-convert", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private Optional<Path> tryConvertWithCalibre(String fileId, Path source, String targetFormat) {
        if (!isCalibreConvertAvailable()) {
            log.debug("Calibre ebook-convert not installed; skipping conversion from {} to {}", source.getFileName(), targetFormat);
            return Optional.empty();
        }
        try {
            String sha = KoReaderPartialMd5.computeSha256(source).substring(0, 16);
            Path cacheDir = properties.configPath().resolve("cache/convert");
            Files.createDirectories(cacheDir);
            String ext = targetFormat.toLowerCase(Locale.ROOT);
            Path out = cacheDir.resolve(fileId + "-" + sha + "." + ext);
            if (Files.isRegularFile(out)) {
                return Optional.of(out);
            }
            Path tmp = cacheDir.resolve(".tmp-" + UUID.randomUUID() + "." + ext);
            try {
                Process p = new ProcessBuilder(
                        "ebook-convert",
                        source.toAbsolutePath().toString(),
                        tmp.toAbsolutePath().toString()
                ).redirectErrorStream(true).start();
                String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                boolean ok = p.waitFor(5, TimeUnit.MINUTES) && p.exitValue() == 0 && Files.isRegularFile(tmp);
                if (!ok) {
                    log.warn("Calibre ebook-convert failed (exit={}): {}", p.exitValue(), output.trim());
                    return Optional.empty();
                }
                Files.move(tmp, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return Optional.of(out);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (Exception e) {
            log.warn("Calibre conversion failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private void deliverMimeEmail(
            EmailProvidersRecord provider,
            String recipient,
            String subject,
            String workTitle,
            Path attachmentPath,
            String attachmentFileName
    ) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(provider.getHost());
        sender.setPort(provider.getPort());
        String secret = providerService.decryptSecret(provider);
        boolean hasAuth = provider.getUsername() != null && !provider.getUsername().isBlank() && secret != null && !secret.isBlank();
        if (hasAuth) {
            sender.setUsername(provider.getUsername());
            sender.setPassword(secret);
        }

        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", String.valueOf(hasAuth));
        props.put("mail.smtp.starttls.enable", String.valueOf(provider.getUseStarttls() == 1));
        props.put("mail.smtp.ssl.enable", String.valueOf(provider.getUseSsl() == 1));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "30000");
        props.put("mail.smtp.writetimeout", "30000");
        if ("GMAIL_OAUTH2".equalsIgnoreCase(provider.getProviderType())) {
            props.put("mail.smtp.auth.mechanisms", "XOAUTH2");
        }

        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(provider.getFromAddress());
            helper.setTo(recipient);
            helper.setSubject(subject);
            helper.setText("Sent from Yolk: " + workTitle, false);
            helper.addAttachment(attachmentFileName, new FileSystemResource(attachmentPath));
            sender.send(message);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to deliver ebook via SMTP: " + e.getMessage());
        }
    }

    private void markAutoSendFailed(String id, int attempts, String error) {
        writeDsl.update(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.STATUS, attempts >= 3 ? "FAILED" : "PENDING")
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ATTEMPTS, attempts)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.LAST_ERROR, error != null && error.length() > 500 ? error.substring(0, 500) : error)
                .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SEND_AFTER, Instant.now().plus(2, ChronoUnit.MINUTES).toString())
                .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID.eq(id))
                .execute();
    }

    private ScheduledAutoSendView toScheduledView(ScheduledAutoSendsRecord r) {
        return new ScheduledAutoSendView(
                r.getId(), r.getUserId(), r.getDeviceId(), r.getWorkId(), r.getMediaFileId(),
                r.getStatus(), r.getSendAfter(), r.getAttempts(), r.getLastError(), r.getSentAt(), r.getCreatedAt()
        );
    }

    private static String sanitizeFileName(String title) {
        String s = (title == null || title.isBlank()) ? "book" : title.replaceAll("[^a-zA-Z0-9._-]+", "_");
        return s.length() > 80 ? s.substring(0, 80) : s;
    }
}
