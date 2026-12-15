package eu.pajonti.yolk.shared;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Exact KOReader partialMD5 algorithm (reproducing LuaJIT 32-bit bit.lshift overflow)
 * plus standard SHA-256 helper for file identity and checksum history (REQ-03-02).
 */
public final class KoReaderPartialMd5 {

    private static final int STEP = 1024;
    private static final int CHUNK_SIZE = 1024;

    private KoReaderPartialMd5() {}

    public static String computePartialMd5(Path file) throws IOException {
        MessageDigest md5 = digest("MD5");
        long fileSize = Files.size(file);
        byte[] buffer = new byte[CHUNK_SIZE];

        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            for (int i = -1; i <= 10; i++) {
                // LuaJIT bit.lshift(1024, 2 * i) masks shift count to 5 bits (0..31) in 32-bit signed int.
                // i = -1 -> shift 30 -> (1024 << 30) == 0; i = 0 -> 1024; i = 1 -> 4096 ... i = 10 -> 1 GiB.
                int shift = (2 * i) & 31;
                long offset = Integer.toUnsignedLong(STEP << shift);
                if (offset >= fileSize) {
                    break;
                }
                raf.seek(offset);
                int read = raf.read(buffer, 0, CHUNK_SIZE);
                if (read > 0) {
                    md5.update(buffer, 0, read);
                }
            }
        }
        return HexFormat.of().formatHex(md5.digest());
    }

    public static String computeSha256(Path file) throws IOException {
        MessageDigest sha = digest("SHA-256");
        byte[] buffer = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                sha.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    public static String computeSha256(byte[] data) {
        return HexFormat.of().formatHex(digest("SHA-256").digest(data));
    }

    private static MessageDigest digest(String algo) {
        try {
            return MessageDigest.getInstance(algo);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algo + " not available", e);
        }
    }
}
