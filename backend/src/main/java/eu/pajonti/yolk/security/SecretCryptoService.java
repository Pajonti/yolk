package eu.pajonti.yolk.security;

import eu.pajonti.yolk.config.PendingRestoreInitializer;
import eu.pajonti.yolk.config.YolkProperties;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Manages the instance master key (/config/.secret.key, 0600) for:
 * - AES-256-GCM encryption of secrets stored in SQLite (settings, OIDC client secret, API credentials).
 * - HMAC-SHA256 signing of BFF session cookies.
 * - Deterministic cryptographic redaction of secrets in URLs/logs/history.
 */
@Service
public class SecretCryptoService {

    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final String ENC_PREFIX = "enc:v1:";

    private static final Pattern URL_USERINFO = Pattern.compile("(https?://)([^/@\\s]+)@", Pattern.CASE_INSENSITIVE);
    private static final Pattern SENSITIVE_QUERY = Pattern.compile("([?&](?:apikey|api_key|token|passkey|password|secret|key|access_token)=)([^&\\s#]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern WEBHOOK_TOKEN_PATH = Pattern.compile("((?:/api/webhooks/\\d+/|/bot\\d+:|/notify/))([^/?\\s#]+)", Pattern.CASE_INSENSITIVE);

    private final SecureRandom secureRandom = new SecureRandom();
    private final SecretKey aesKey;
    private final byte[] hmacKey;

    public SecretCryptoService(YolkProperties properties) {
        byte[] master = loadOrGenerateMasterKey(properties.configPath().resolve(".secret.key"));
        this.aesKey = new SecretKeySpec(deriveSubKey(master, "yolk-aes-256-gcm"), "AES");
        this.hmacKey = deriveSubKey(master, "yolk-hmac-sha256");
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return plaintext;
        }
        if (plaintext.startsWith(ENC_PREFIX)) {
            return plaintext;
        }
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
            return ENC_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt secret", e);
        }
    }

    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(ENC_PREFIX)) {
            return stored;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(stored.substring(ENC_PREFIX.length()));
            byte[] iv = new byte[GCM_IV_BYTES];
            byte[] ciphertext = new byte[combined.length - GCM_IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
            System.arraycopy(ciphertext.length > 0 ? combined : iv, GCM_IV_BYTES, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decrypt secret (corrupted ciphertext or mismatched master key)", e);
        }
    }

    public String hmacSha256Base64Url(String payload) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256Raw(payload));
    }

    public boolean verifyHmacSha256(String payload, String expectedBase64Url) {
        if (payload == null || expectedBase64Url == null) {
            return false;
        }
        byte[] computed = hmacSha256Raw(payload);
        try {
            byte[] provided = Base64.getUrlDecoder().decode(expectedBase64Url);
            return MessageDigest.isEqual(computed, provided);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public String randomToken(int bytes) {
        byte[] buf = new byte[bytes];
        secureRandom.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    /**
     * Deterministically redacts secrets in URLs and text while preserving identity correlation via HMAC tag.
     */
    public String redactText(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String step1 = URL_USERINFO.matcher(input).replaceAll(mr -> mr.group(1) + redactedTag(mr.group(2)) + "@");
        String step2 = SENSITIVE_QUERY.matcher(step1).replaceAll(mr -> mr.group(1) + redactedTag(mr.group(2)));
        return WEBHOOK_TOKEN_PATH.matcher(step2).replaceAll(mr -> mr.group(1) + redactedTag(mr.group(2)));
    }

    public String redactedTag(String secret) {
        String hex = HexFormat.of().formatHex(hmacSha256Raw("redact:" + secret));
        return "REDACTED-" + hex.substring(0, 12);
    }

    private byte[] hmacSha256Raw(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    private byte[] deriveSubKey(byte[] master, String purpose) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to derive key", e);
        }
    }

    private byte[] loadOrGenerateMasterKey(Path keyFile) {
        try {
            if (Files.exists(keyFile)) {
                String encoded = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
                byte[] decoded = Base64.getDecoder().decode(encoded);
                if (decoded.length >= 32) {
                    return decoded;
                }
            }
            Files.createDirectories(keyFile.getParent());
            byte[] key = new byte[32];
            secureRandom.nextBytes(key);
            Files.writeString(keyFile, Base64.getEncoder().encodeToString(key) + "\n", StandardCharsets.UTF_8);
            PendingRestoreInitializer.setOwnerOnlyPermissions(keyFile);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to load or persist master key at " + keyFile, e);
        }
    }
}
