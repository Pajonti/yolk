package eu.pajonti.yolk.protocols.email;

import eu.pajonti.yolk.jooq.tables.EmailProviders;
import eu.pajonti.yolk.jooq.tables.EreaderDevices;
import eu.pajonti.yolk.jooq.tables.records.EmailProvidersRecord;
import eu.pajonti.yolk.jooq.tables.records.EreaderDevicesRecord;
import eu.pajonti.yolk.security.Permission;
import eu.pajonti.yolk.security.SecretCryptoService;
import eu.pajonti.yolk.security.YolkPrincipal;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Manages multi-SMTP / Gmail OAuth2 email providers and private/shared e-reader destination devices
 * (Kindle, Kobo, PocketBook, Tolino, Generic) with AES-256-GCM secret encryption.
 */
@Service
public class EmailProviderService {

    private static final Set<String> VALID_PROVIDER_TYPES = Set.of("SMTP", "GMAIL_OAUTH2");
    private static final Set<String> VALID_DEVICE_TYPES = Set.of("KINDLE", "KOBO", "POCKETBOOK", "TOLINO", "GENERIC");
    private static final Set<String> VALID_FORMATS = Set.of("EPUB", "MOBI", "AZW3", "PDF");

    public record EmailProviderView(
            String id,
            String userId,
            String name,
            String providerType,
            String host,
            int port,
            String username,
            boolean hasSecret,
            String fromAddress,
            boolean useStarttls,
            boolean useSsl,
            boolean shared,
            boolean isDefault,
            String createdAt
    ) {}

    public record UpsertEmailProviderRequest(
            String name,
            String providerType,
            String host,
            Integer port,
            String username,
            String passwordOrToken,
            String fromAddress,
            Boolean useStarttls,
            Boolean useSsl,
            Boolean shared,
            Boolean isDefault
    ) {}

    public record EreaderDeviceView(
            String id,
            String userId,
            String providerId,
            String name,
            String email,
            String deviceType,
            String preferredFormat,
            String customSubject,
            boolean shared,
            boolean isDefault,
            boolean autoSendEnabled,
            int autoSendDelayMinutes,
            String createdAt
    ) {}

    public record UpsertEreaderDeviceRequest(
            String providerId,
            String name,
            String email,
            String deviceType,
            String preferredFormat,
            String customSubject,
            Boolean shared,
            Boolean isDefault,
            Boolean autoSendEnabled,
            Integer autoSendDelayMinutes
    ) {}

    private final DSLContext readDsl;
    private final DSLContext writeDsl;
    private final SecretCryptoService crypto;

    public EmailProviderService(
            @Qualifier("readDsl") DSLContext readDsl,
            @Qualifier("writeDsl") DSLContext writeDsl,
            SecretCryptoService crypto
    ) {
        this.readDsl = readDsl;
        this.writeDsl = writeDsl;
        this.crypto = crypto;
    }

    // -------------------------------------------------------------------------
    // Email Providers (SMTP / Gmail OAuth2)
    // -------------------------------------------------------------------------

    public List<EmailProviderView> listProviders(YolkPrincipal principal) {
        assertSendAllowed(principal);
        return readDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                .where(EmailProviders.EMAIL_PROVIDERS.USER_ID.eq(principal.userId())
                        .or(EmailProviders.EMAIL_PROVIDERS.IS_SHARED.eq(1)))
                .orderBy(EmailProviders.EMAIL_PROVIDERS.IS_DEFAULT.desc(), EmailProviders.EMAIL_PROVIDERS.NAME.asc())
                .fetch(this::toProviderView);
    }

    @Transactional
    public EmailProviderView createProvider(YolkPrincipal principal, UpsertEmailProviderRequest req) {
        assertSendAllowed(principal);
        if (req == null || req.name() == null || req.name().isBlank() || req.fromAddress() == null || req.fromAddress().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provider name and fromAddress are required");
        }
        String type = req.providerType() == null ? "SMTP" : req.providerType().trim().toUpperCase(Locale.ROOT);
        if (!VALID_PROVIDER_TYPES.contains(type)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported providerType: " + type);
        }
        boolean shared = Boolean.TRUE.equals(req.shared()) && principal.isAdmin();
        boolean isDef = Boolean.TRUE.equals(req.isDefault());
        String host = "GMAIL_OAUTH2".equals(type) ? "smtp.gmail.com" : (req.host() == null ? "" : req.host().trim());
        int port = req.port() != null ? Math.clamp(req.port(), 1, 65535) : ("GMAIL_OAUTH2".equals(type) ? 587 : 587);
        if (host.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SMTP host is required");
        }

        if (isDef) {
            writeDsl.update(EmailProviders.EMAIL_PROVIDERS)
                    .set(EmailProviders.EMAIL_PROVIDERS.IS_DEFAULT, 0)
                    .where(EmailProviders.EMAIL_PROVIDERS.USER_ID.eq(principal.userId()))
                    .execute();
        }

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(EmailProviders.EMAIL_PROVIDERS)
                .set(EmailProviders.EMAIL_PROVIDERS.ID, id)
                .set(EmailProviders.EMAIL_PROVIDERS.USER_ID, principal.userId())
                .set(EmailProviders.EMAIL_PROVIDERS.NAME, req.name().trim())
                .set(EmailProviders.EMAIL_PROVIDERS.PROVIDER_TYPE, type)
                .set(EmailProviders.EMAIL_PROVIDERS.HOST, host)
                .set(EmailProviders.EMAIL_PROVIDERS.PORT, port)
                .set(EmailProviders.EMAIL_PROVIDERS.USERNAME, blankToNull(req.username()))
                .set(EmailProviders.EMAIL_PROVIDERS.PASSWORD_ENC, req.passwordOrToken() != null && !req.passwordOrToken().isBlank()
                        ? crypto.encrypt(req.passwordOrToken()) : null)
                .set(EmailProviders.EMAIL_PROVIDERS.FROM_ADDRESS, req.fromAddress().trim())
                .set(EmailProviders.EMAIL_PROVIDERS.USE_STARTTLS, req.useStarttls() == null || req.useStarttls() ? 1 : 0)
                .set(EmailProviders.EMAIL_PROVIDERS.USE_SSL, Boolean.TRUE.equals(req.useSsl()) ? 1 : 0)
                .set(EmailProviders.EMAIL_PROVIDERS.IS_SHARED, shared ? 1 : 0)
                .set(EmailProviders.EMAIL_PROVIDERS.IS_DEFAULT, isDef ? 1 : 0)
                .set(EmailProviders.EMAIL_PROVIDERS.CREATED_AT, now)
                .set(EmailProviders.EMAIL_PROVIDERS.UPDATED_AT, now)
                .execute();

        return toProviderView(writeDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                .where(EmailProviders.EMAIL_PROVIDERS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public EmailProviderView updateProvider(YolkPrincipal principal, String id, UpsertEmailProviderRequest req) {
        assertSendAllowed(principal);
        EmailProvidersRecord rec = requireWritableProvider(principal, id);
        var upd = writeDsl.update(EmailProviders.EMAIL_PROVIDERS)
                .set(EmailProviders.EMAIL_PROVIDERS.UPDATED_AT, Instant.now().toString());
        if (req.name() != null && !req.name().isBlank()) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.NAME, req.name().trim());
        if (req.host() != null && !req.host().isBlank()) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.HOST, req.host().trim());
        if (req.port() != null) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.PORT, Math.clamp(req.port(), 1, 65535));
        if (req.username() != null) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.USERNAME, blankToNull(req.username()));
        if (req.passwordOrToken() != null && !req.passwordOrToken().isBlank()) {
            upd = upd.set(EmailProviders.EMAIL_PROVIDERS.PASSWORD_ENC, crypto.encrypt(req.passwordOrToken()));
        }
        if (req.fromAddress() != null && !req.fromAddress().isBlank()) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.FROM_ADDRESS, req.fromAddress().trim());
        if (req.useStarttls() != null) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.USE_STARTTLS, req.useStarttls() ? 1 : 0);
        if (req.useSsl() != null) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.USE_SSL, req.useSsl() ? 1 : 0);
        if (req.shared() != null && principal.isAdmin()) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.IS_SHARED, req.shared() ? 1 : 0);
        if (req.isDefault() != null) upd = upd.set(EmailProviders.EMAIL_PROVIDERS.IS_DEFAULT, req.isDefault() ? 1 : 0);
        upd.where(EmailProviders.EMAIL_PROVIDERS.ID.eq(rec.getId())).execute();

        return toProviderView(writeDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                .where(EmailProviders.EMAIL_PROVIDERS.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteProvider(YolkPrincipal principal, String id) {
        assertSendAllowed(principal);
        requireWritableProvider(principal, id);
        writeDsl.deleteFrom(EmailProviders.EMAIL_PROVIDERS).where(EmailProviders.EMAIL_PROVIDERS.ID.eq(id)).execute();
    }

    // -------------------------------------------------------------------------
    // e-Reader Devices
    // -------------------------------------------------------------------------

    public List<EreaderDeviceView> listDevices(YolkPrincipal principal) {
        assertSendAllowed(principal);
        return readDsl.selectFrom(EreaderDevices.EREADER_DEVICES)
                .where(EreaderDevices.EREADER_DEVICES.USER_ID.eq(principal.userId())
                        .or(EreaderDevices.EREADER_DEVICES.IS_SHARED.eq(1)))
                .orderBy(EreaderDevices.EREADER_DEVICES.IS_DEFAULT.desc(), EreaderDevices.EREADER_DEVICES.NAME.asc())
                .fetch(this::toDeviceView);
    }

    @Transactional
    public EreaderDeviceView createDevice(YolkPrincipal principal, UpsertEreaderDeviceRequest req) {
        assertSendAllowed(principal);
        if (req == null || req.name() == null || req.name().isBlank() || req.email() == null || !req.email().contains("@")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid device name and email address are required");
        }
        String dtype = req.deviceType() == null ? "KINDLE" : req.deviceType().trim().toUpperCase(Locale.ROOT);
        if (!VALID_DEVICE_TYPES.contains(dtype)) dtype = "GENERIC";
        String fmt = req.preferredFormat() == null ? "EPUB" : req.preferredFormat().trim().toUpperCase(Locale.ROOT);
        if (!VALID_FORMATS.contains(fmt)) fmt = "EPUB";
        int delay = req.autoSendDelayMinutes() != null ? Math.clamp(req.autoSendDelayMinutes(), 1, 60) : 5;
        boolean shared = Boolean.TRUE.equals(req.shared()) && principal.isAdmin();

        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        writeDsl.insertInto(EreaderDevices.EREADER_DEVICES)
                .set(EreaderDevices.EREADER_DEVICES.ID, id)
                .set(EreaderDevices.EREADER_DEVICES.USER_ID, principal.userId())
                .set(EreaderDevices.EREADER_DEVICES.PROVIDER_ID, blankToNull(req.providerId()))
                .set(EreaderDevices.EREADER_DEVICES.NAME, req.name().trim())
                .set(EreaderDevices.EREADER_DEVICES.EMAIL, req.email().trim())
                .set(EreaderDevices.EREADER_DEVICES.DEVICE_TYPE, dtype)
                .set(EreaderDevices.EREADER_DEVICES.PREFERRED_FORMAT, fmt)
                .set(EreaderDevices.EREADER_DEVICES.CUSTOM_SUBJECT, blankToNull(req.customSubject()))
                .set(EreaderDevices.EREADER_DEVICES.IS_SHARED, shared ? 1 : 0)
                .set(EreaderDevices.EREADER_DEVICES.IS_DEFAULT, Boolean.TRUE.equals(req.isDefault()) ? 1 : 0)
                .set(EreaderDevices.EREADER_DEVICES.AUTO_SEND_ENABLED, Boolean.TRUE.equals(req.autoSendEnabled()) ? 1 : 0)
                .set(EreaderDevices.EREADER_DEVICES.AUTO_SEND_DELAY_MINUTES, delay)
                .set(EreaderDevices.EREADER_DEVICES.CREATED_AT, now)
                .set(EreaderDevices.EREADER_DEVICES.UPDATED_AT, now)
                .execute();

        return toDeviceView(writeDsl.selectFrom(EreaderDevices.EREADER_DEVICES)
                .where(EreaderDevices.EREADER_DEVICES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public EreaderDeviceView updateDevice(YolkPrincipal principal, String id, UpsertEreaderDeviceRequest req) {
        assertSendAllowed(principal);
        EreaderDevicesRecord rec = requireWritableDevice(principal, id);
        var upd = writeDsl.update(EreaderDevices.EREADER_DEVICES)
                .set(EreaderDevices.EREADER_DEVICES.UPDATED_AT, Instant.now().toString());
        if (req.providerId() != null) upd = upd.set(EreaderDevices.EREADER_DEVICES.PROVIDER_ID, blankToNull(req.providerId()));
        if (req.name() != null && !req.name().isBlank()) upd = upd.set(EreaderDevices.EREADER_DEVICES.NAME, req.name().trim());
        if (req.email() != null && req.email().contains("@")) upd = upd.set(EreaderDevices.EREADER_DEVICES.EMAIL, req.email().trim());
        if (req.deviceType() != null && VALID_DEVICE_TYPES.contains(req.deviceType().toUpperCase(Locale.ROOT))) {
            upd = upd.set(EreaderDevices.EREADER_DEVICES.DEVICE_TYPE, req.deviceType().toUpperCase(Locale.ROOT));
        }
        if (req.preferredFormat() != null && VALID_FORMATS.contains(req.preferredFormat().toUpperCase(Locale.ROOT))) {
            upd = upd.set(EreaderDevices.EREADER_DEVICES.PREFERRED_FORMAT, req.preferredFormat().toUpperCase(Locale.ROOT));
        }
        if (req.customSubject() != null) upd = upd.set(EreaderDevices.EREADER_DEVICES.CUSTOM_SUBJECT, blankToNull(req.customSubject()));
        if (req.shared() != null && principal.isAdmin()) upd = upd.set(EreaderDevices.EREADER_DEVICES.IS_SHARED, req.shared() ? 1 : 0);
        if (req.isDefault() != null) upd = upd.set(EreaderDevices.EREADER_DEVICES.IS_DEFAULT, req.isDefault() ? 1 : 0);
        if (req.autoSendEnabled() != null) upd = upd.set(EreaderDevices.EREADER_DEVICES.AUTO_SEND_ENABLED, req.autoSendEnabled() ? 1 : 0);
        if (req.autoSendDelayMinutes() != null) upd = upd.set(EreaderDevices.EREADER_DEVICES.AUTO_SEND_DELAY_MINUTES, Math.clamp(req.autoSendDelayMinutes(), 1, 60));
        upd.where(EreaderDevices.EREADER_DEVICES.ID.eq(rec.getId())).execute();

        return toDeviceView(writeDsl.selectFrom(EreaderDevices.EREADER_DEVICES)
                .where(EreaderDevices.EREADER_DEVICES.ID.eq(id)).fetchOne());
    }

    @Transactional
    public void deleteDevice(YolkPrincipal principal, String id) {
        assertSendAllowed(principal);
        requireWritableDevice(principal, id);
        writeDsl.deleteFrom(EreaderDevices.EREADER_DEVICES).where(EreaderDevices.EREADER_DEVICES.ID.eq(id)).execute();
    }

    public EmailProvidersRecord resolveProviderForSend(YolkPrincipal principal, String preferredProviderId) {
        if (preferredProviderId != null && !preferredProviderId.isBlank()) {
            EmailProvidersRecord p = readDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                    .where(EmailProviders.EMAIL_PROVIDERS.ID.eq(preferredProviderId))
                    .and(EmailProviders.EMAIL_PROVIDERS.USER_ID.eq(principal.userId())
                            .or(EmailProviders.EMAIL_PROVIDERS.IS_SHARED.eq(1)))
                    .fetchOne();
            if (p != null) return p;
        }
        EmailProvidersRecord userDefault = readDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                .where(EmailProviders.EMAIL_PROVIDERS.USER_ID.eq(principal.userId()))
                .orderBy(EmailProviders.EMAIL_PROVIDERS.IS_DEFAULT.desc(), EmailProviders.EMAIL_PROVIDERS.CREATED_AT.asc())
                .limit(1)
                .fetchOne();
        if (userDefault != null) return userDefault;
        EmailProvidersRecord shared = readDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                .where(EmailProviders.EMAIL_PROVIDERS.IS_SHARED.eq(1))
                .orderBy(EmailProviders.EMAIL_PROVIDERS.IS_DEFAULT.desc(), EmailProviders.EMAIL_PROVIDERS.CREATED_AT.asc())
                .limit(1)
                .fetchOne();
        if (shared == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "No SMTP/Gmail provider configured for Send-to-eReader");
        }
        return shared;
    }

    public EreaderDevicesRecord resolveAccessibleDevice(YolkPrincipal principal, String deviceId) {
        EreaderDevicesRecord dev = readDsl.selectFrom(EreaderDevices.EREADER_DEVICES)
                .where(EreaderDevices.EREADER_DEVICES.ID.eq(deviceId))
                .and(EreaderDevices.EREADER_DEVICES.USER_ID.eq(principal.userId())
                        .or(EreaderDevices.EREADER_DEVICES.IS_SHARED.eq(1)))
                .fetchOne();
        if (dev == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "e-Reader device not found");
        }
        return dev;
    }

    public String decryptSecret(EmailProvidersRecord provider) {
        return provider.getPasswordEnc() == null ? null : crypto.decrypt(provider.getPasswordEnc());
    }

    public void assertSendAllowed(YolkPrincipal principal) {
        if (principal.isRequesterOnly() || !principal.has(Permission.CAN_SEND_EMAIL)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing CAN_SEND_EMAIL permission");
        }
    }

    private EmailProvidersRecord requireWritableProvider(YolkPrincipal principal, String id) {
        EmailProvidersRecord rec = writeDsl.selectFrom(EmailProviders.EMAIL_PROVIDERS)
                .where(EmailProviders.EMAIL_PROVIDERS.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Email provider not found");
        if (!rec.getUserId().equals(principal.userId()) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not allowed to modify this provider");
        }
        return rec;
    }

    private EreaderDevicesRecord requireWritableDevice(YolkPrincipal principal, String id) {
        EreaderDevicesRecord rec = writeDsl.selectFrom(EreaderDevices.EREADER_DEVICES)
                .where(EreaderDevices.EREADER_DEVICES.ID.eq(id)).fetchOne();
        if (rec == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "e-Reader device not found");
        if (!rec.getUserId().equals(principal.userId()) && !principal.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not allowed to modify this device");
        }
        return rec;
    }

    private EmailProviderView toProviderView(EmailProvidersRecord r) {
        return new EmailProviderView(
                r.getId(), r.getUserId(), r.getName(), r.getProviderType(), r.getHost(), r.getPort(),
                r.getUsername(), r.getPasswordEnc() != null && !r.getPasswordEnc().isBlank(),
                r.getFromAddress(), r.getUseStarttls() == 1, r.getUseSsl() == 1,
                r.getIsShared() == 1, r.getIsDefault() == 1, r.getCreatedAt()
        );
    }

    private EreaderDeviceView toDeviceView(EreaderDevicesRecord r) {
        return new EreaderDeviceView(
                r.getId(), r.getUserId(), r.getProviderId(), r.getName(), r.getEmail(),
                r.getDeviceType(), r.getPreferredFormat(), r.getCustomSubject(),
                r.getIsShared() == 1, r.getIsDefault() == 1,
                r.getAutoSendEnabled() == 1, r.getAutoSendDelayMinutes(), r.getCreatedAt()
        );
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
