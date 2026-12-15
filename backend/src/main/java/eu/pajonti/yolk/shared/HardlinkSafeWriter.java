package eu.pajonti.yolk.shared;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * ADR-03 Hardlink-safe file mutation writer.
 * Checks POSIX unix:nlink before touching media files so BitTorrent hardlinks in /downloads are never corrupted.
 */
public final class HardlinkSafeWriter {

    public enum StoragePolicy {
        READ_ONLY,
        SAFE_COPY_ON_WRITE,
        IN_PLACE
    }

    @FunctionalInterface
    public interface FileContentWriter {
        void write(Path tempFile) throws IOException;
    }

    public record WriteResult(
            Path path,
            boolean brokeHardlink,
            Long inode,
            long sizeBytes,
            long mtimeMs
    ) {}

    private HardlinkSafeWriter() {}

    public static int linkCount(Path path) {
        if (!Files.exists(path)) {
            return 0;
        }
        try {
            Object attr = Files.getAttribute(path, "unix:nlink");
            if (attr instanceof Number n) {
                return n.intValue();
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem fallback
        }
        return 1;
    }

    public static Long readInode(Path path) {
        if (!Files.exists(path)) {
            return null;
        }
        try {
            Object attr = Files.getAttribute(path, "unix:ino");
            if (attr instanceof Number n) {
                return n.longValue();
            }
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem fallback
        }
        return null;
    }

    public static WriteResult writeSafely(Path target, StoragePolicy policy, FileContentWriter writer) throws IOException {
        if (policy == StoragePolicy.READ_ONLY) {
            throw new IllegalStateException("Refusing to write media file under READ_ONLY storage policy: " + target);
        }
        Path absTarget = target.toAbsolutePath().normalize();
        Path parent = absTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        int linksBefore = linkCount(absTarget);
        Path tempFile = (parent != null ? parent : Path.of("."))
                .resolve(".yolk-tmp-" + UUID.randomUUID() + ".tmp");

        try {
            writer.write(tempFile);
            if (!Files.exists(tempFile)) {
                throw new IOException("Writer did not produce temporary file: " + tempFile);
            }

            boolean brokeHardlink = false;
            if (policy == StoragePolicy.IN_PLACE && Files.exists(absTarget)) {
                // Explicitly requested in-place write preserving existing inode
                byte[] bytes = Files.readAllBytes(tempFile);
                Files.write(absTarget, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                Files.deleteIfExists(tempFile);
            } else {
                // SAFE_COPY_ON_WRITE (or new file): atomic rename replaces only this directory entry,
                // leaving any hardlinked sibling inode (e.g. /downloads torrent seed) completely untouched.
                brokeHardlink = linksBefore > 1;
                try {
                    Files.move(tempFile, absTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tempFile, absTarget, StandardCopyOption.REPLACE_EXISTING);
                }
            }

            long size = Files.size(absTarget);
            long mtime = Files.getLastModifiedTime(absTarget).toMillis();
            return new WriteResult(absTarget, brokeHardlink, readInode(absTarget), size, mtime);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
                // Best effort cleanup
            }
            throw e;
        }
    }
}
