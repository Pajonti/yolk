package eu.pajonti.yolk.acquisition.pipeline;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Hardened ZIP extractor protecting Usenet/archive post-processing against:
 * - Zip-Slip path traversal (strict canonical destination confinement)
 * - Zip-Bombs (max 20 archives, max 2,000 entries, max 4 GiB uncompressed, max 100x compression ratio)
 * - Disk exhaustion (>= 64 MiB free disk space check)
 * - Partial extraction leaks (full atomic rollback of created files on any violation)
 */
public final class SafeZipExtractor {

    public static final int MAX_ARCHIVES = 20;
    public static final int MAX_ENTRIES = 2_000;
    public static final long MAX_UNCOMPRESSED_BYTES = 4L * 1024L * 1024L * 1024L; // 4 GiB
    public static final double MAX_COMPRESSION_RATIO = 100.0;
    public static final long MIN_FREE_DISK_BYTES = 64L * 1024L * 1024L; // 64 MiB

    private SafeZipExtractor() {}

    public static final class ZipSecurityException extends IOException {
        public ZipSecurityException(String message) {
            super(message);
        }
    }

    public static List<Path> extractAllSafely(List<Path> zipArchives, Path destinationDir) throws IOException {
        if (zipArchives == null || zipArchives.isEmpty()) return List.of();
        if (zipArchives.size() > MAX_ARCHIVES) {
            throw new ZipSecurityException("Archive count " + zipArchives.size() + " exceeds hard limit of " + MAX_ARCHIVES);
        }

        Path canonicalDest = destinationDir.toAbsolutePath().normalize();
        Files.createDirectories(canonicalDest);
        checkFreeDiskSpace(canonicalDest);

        List<Path> createdFiles = new ArrayList<>();
        List<Path> createdDirs = new ArrayList<>();
        int totalEntries = 0;
        long totalUncompressed = 0L;
        byte[] buffer = new byte[16 * 1024];

        try {
            for (Path zipPath : zipArchives) {
                long archiveFileSize = Math.max(1L, Files.size(zipPath));
                long archiveUncompressed = 0L;

                try (InputStream fis = Files.newInputStream(zipPath);
                     ZipInputStream zis = new ZipInputStream(fis)) {
                    ZipEntry entry;
                    while ((entry = zis.getNextEntry()) != null) {
                        totalEntries++;
                        if (totalEntries > MAX_ENTRIES) {
                            throw new ZipSecurityException("Archive entry count exceeds hard limit of " + MAX_ENTRIES);
                        }

                        String name = entry.getName().replace('\\', '/');
                        if (name.startsWith("/") || name.contains("..")) {
                            throw new ZipSecurityException("Zip-Slip traversal detected in entry: " + entry.getName());
                        }
                        Path resolved = canonicalDest.resolve(name).normalize();
                        if (!resolved.startsWith(canonicalDest)) {
                            throw new ZipSecurityException("Zip-Slip escape detected for entry: " + entry.getName());
                        }

                        if (entry.isDirectory()) {
                            if (!Files.exists(resolved)) {
                                Files.createDirectories(resolved);
                                createdDirs.add(resolved);
                            }
                            zis.closeEntry();
                            continue;
                        }

                        Path parent = resolved.getParent();
                        if (parent != null && !Files.exists(parent)) {
                            Files.createDirectories(parent);
                            createdDirs.add(parent);
                        }

                        long entryWritten = 0L;
                        try (OutputStream out = Files.newOutputStream(resolved)) {
                            createdFiles.add(resolved);
                            int read;
                            while ((read = zis.read(buffer)) != -1) {
                                entryWritten += read;
                                totalUncompressed += read;
                                archiveUncompressed += read;

                                if (totalUncompressed > MAX_UNCOMPRESSED_BYTES) {
                                    throw new ZipSecurityException("Uncompressed size exceeds hard limit of 4 GiB");
                                }
                                long compressedRef = entry.getCompressedSize() > 0 ? entry.getCompressedSize() : archiveFileSize;
                                if (entryWritten > 1024 * 1024 && compressedRef > 0) {
                                    double ratio = (double) entryWritten / compressedRef;
                                    if (ratio > MAX_COMPRESSION_RATIO) {
                                        throw new ZipSecurityException(
                                                String.format("Zip-Bomb compression ratio %.1fx exceeds limit %.0fx", ratio, MAX_COMPRESSION_RATIO));
                                    }
                                }
                                if (archiveUncompressed > 1024 * 1024 && ((double) archiveUncompressed / archiveFileSize) > MAX_COMPRESSION_RATIO) {
                                    throw new ZipSecurityException("Zip-Bomb archive expansion ratio exceeds 100x limit");
                                }
                                out.write(buffer, 0, read);
                            }
                        }
                        zis.closeEntry();
                    }
                }
            }
            return createdFiles;
        } catch (IOException | RuntimeException e) {
            rollback(createdFiles, createdDirs);
            throw e;
        }
    }

    private static void checkFreeDiskSpace(Path dir) throws IOException {
        FileStore store = Files.getFileStore(dir);
        if (store.getUsableSpace() < MIN_FREE_DISK_BYTES) {
            throw new ZipSecurityException("Insufficient free disk space (< 64 MiB) for archive extraction");
        }
    }

    private static void rollback(List<Path> files, List<Path> dirs) {
        for (int i = files.size() - 1; i >= 0; i--) {
            try { Files.deleteIfExists(files.get(i)); } catch (Exception ignored) {}
        }
        dirs.stream()
                .sorted(Comparator.comparingInt((Path p) -> p.getNameCount()).reversed())
                .forEach(d -> {
                    try { Files.deleteIfExists(d); } catch (Exception ignored) {}
                });
    }
}
