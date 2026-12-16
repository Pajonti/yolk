package eu.pajonti.yolk.acquisition.pipeline;

import eu.pajonti.yolk.acquisition.search.ProfilesService;
import eu.pajonti.yolk.acquisition.search.ReleaseDecisionEngine;
import eu.pajonti.yolk.ingestion.extractors.ExtractedMetadata;
import eu.pajonti.yolk.ingestion.extractors.MetadataExtractionPipeline;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.shared.FormatSniffer;
import eu.pajonti.yolk.shared.TextNormalizer;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Hardened post-download validator executing before library placement:
 * 1) Filters Usenet/torrent junk artifacts (.par2, .nfo, .sfv, .nzb, .srr, macOS resource forks)
 * 2) Extracts .zip containers via SafeZipExtractor (anti-Zip-Slip & anti-Zip-Bomb)
 * 3) Validates magic bytes via FormatSniffer against the target QualityProfile
 * 4) Validates embedded language (EPUB/MOBI dc:language or majority vote up to 50 audio tracks)
 *    -> IMPORT_BLOCKED (with BOOK blocklist) if disallowed, or LANGUAGE_CORRECTED if allowed & different
 * 5) Content Check (OFF/WARN/BLOCK, forced BLOCK for slskd and upgrades) comparing embedded title/author
 */
@Service
public class PostDownloadValidator {

    private static final Set<String> IGNORED_ARTIFACT_EXTS = Set.of(
            "par2", "par", "nfo", "sfv", "nzb", "srr", "srs", "url", "lnk", "cue", "m3u", "m3u8", "log", "md5", "sha1", "sha256"
    );
    private static final int MAX_AUDIO_TRACKS_LANGUAGE_VOTE = 50;

    private final MetadataExtractionPipeline extractionPipeline;
    private final SettingsRegistry settingsRegistry;

    public PostDownloadValidator(MetadataExtractionPipeline extractionPipeline, SettingsRegistry settingsRegistry) {
        this.extractionPipeline = extractionPipeline;
        this.settingsRegistry = settingsRegistry;
    }

    public record ValidationResult(
            boolean ok,
            boolean blocked,
            String blocklistScope,        // BOOK | RELEASE | null
            String failureReason,
            List<String> warnings,
            List<Path> mediaFiles,
            FormatSniffer.DetectedFormat primaryFormat,
            ExtractedMetadata extractedMetadata,
            String detectedLanguage,
            boolean languageCorrected,
            Path tempExtractionDir
    ) {}

    public ValidationResult validate(
            Path sourcePath,
            String expectedWorkTitle,
            List<String> expectedAuthors,
            String expectedWorkLanguage,
            String mediaSlot,
            ProfilesService.QualityProfileView qualityProfile,
            ProfilesService.MetadataProfileView metadataProfile,
            boolean isUpgrade,
            boolean isSlskd
    ) {
        List<String> warnings = new ArrayList<>();
        Path tempExtractDir = null;

        try {
            if (sourcePath == null || !Files.exists(sourcePath)) {
                return fail("Download path does not exist: " + sourcePath, null);
            }

            List<Path> rawFiles = collectCandidateFiles(sourcePath);
            List<Path> zipContainers = new ArrayList<>();
            List<Path> directMedia = new ArrayList<>();

            for (Path p : rawFiles) {
                String name = p.getFileName().toString();
                if (name.startsWith(".") || name.startsWith("._") || name.equalsIgnoreCase("Thumbs.db")) {
                    continue;
                }
                String ext = FormatSniffer.extractExtension(name);
                if (IGNORED_ARTIFACT_EXTS.contains(ext)) {
                    continue;
                }
                if ("zip".equals(ext)) {
                    zipContainers.add(p);
                } else if (FormatSniffer.isSupportedExtension(name)) {
                    directMedia.add(p);
                }
            }

            // Safely extract any Usenet .zip container archives
            if (!zipContainers.isEmpty()) {
                tempExtractDir = Files.createTempDirectory("yolk-dl-extract-");
                List<Path> extracted = SafeZipExtractor.extractAllSafely(zipContainers, tempExtractDir);
                for (Path ex : extracted) {
                    String name = ex.getFileName().toString();
                    String ext = FormatSniffer.extractExtension(name);
                    if (!name.startsWith(".") && !IGNORED_ARTIFACT_EXTS.contains(ext) && FormatSniffer.isSupportedExtension(name)) {
                        directMedia.add(ex);
                    }
                }
            }

            if (directMedia.isEmpty()) {
                return fail("No supported ebook/comic/audiobook media files found after filtering artifacts", tempExtractDir);
            }

            // Magic-bytes sniffing via FormatSniffer
            List<Path> validSlotMedia = new ArrayList<>();
            FormatSniffer.DetectedFormat primaryFormat = FormatSniffer.DetectedFormat.UNKNOWN;
            List<String> allowedFormats = qualityProfile == null ? List.of() : qualityProfile.formats();

            for (Path candidate : directMedia) {
                FormatSniffer.DetectedFormat detected = FormatSniffer.sniff(candidate);
                if (detected == FormatSniffer.DetectedFormat.UNKNOWN) {
                    warnings.add("Ignored unrecognized or disguised file: " + candidate.getFileName());
                    continue;
                }
                if (!slotMatches(mediaSlot, detected.slot())) {
                    continue;
                }
                if (!allowedFormats.isEmpty() && !allowedFormats.contains(detected.name())) {
                    warnings.add("Skipped format " + detected.name() + " not in QualityProfile " + qualityProfile.name());
                    continue;
                }
                if (primaryFormat == FormatSniffer.DetectedFormat.UNKNOWN) {
                    primaryFormat = detected;
                }
                validSlotMedia.add(candidate);
            }

            if (validSlotMedia.isEmpty() || primaryFormat == FormatSniffer.DetectedFormat.UNKNOWN) {
                return block("RELEASE", "Magic-bytes format validation failed: no files match target slot "
                        + mediaSlot + " and QualityProfile " + (qualityProfile != null ? qualityProfile.name() : ""), tempExtractDir);
            }

            // Extract embedded metadata
            Path rootRef = Files.isDirectory(sourcePath) ? sourcePath : sourcePath.getParent();
            ExtractedMetadata extractedMeta;
            String detectedLang;
            if ("AUDIOBOOK".equalsIgnoreCase(mediaSlot)) {
                validSlotMedia.sort(Comparator.comparing(p -> p.getFileName().toString()));
                extractedMeta = extractionPipeline.extractForAudioFolder(rootRef, validSlotMedia.getFirst().getParent(), validSlotMedia,
                        List.of("embedded_tags", "sidecar_json", "opf_file"));
                detectedLang = voteAudioLanguage(validSlotMedia, extractedMeta);
            } else {
                extractedMeta = extractionPipeline.extractForFile(rootRef, validSlotMedia.getFirst(), primaryFormat,
                        List.of("embedded_tags", "opf_file", "sidecar_json"));
                detectedLang = normalizeLang(extractedMeta.getLanguage());
            }

            // Language verification
            boolean languageCorrected = false;
            List<String> allowedLangs = metadataProfile == null ? List.of() : metadataProfile.allowedLanguages();
            if (detectedLang != null && !detectedLang.isBlank()) {
                if (!allowedLangs.isEmpty() && !allowedLangs.contains(detectedLang)) {
                    return block("BOOK", "Embedded language '" + detectedLang + "' is disallowed by MetadataProfile " + allowedLangs, tempExtractDir);
                }
                String expectedNorm = normalizeLang(expectedWorkLanguage);
                if (expectedNorm != null && !expectedNorm.isBlank() && !expectedNorm.equals(detectedLang)) {
                    languageCorrected = true;
                    warnings.add("Language corrected from '" + expectedNorm + "' to '" + detectedLang + "'");
                }
            }

            // Content Check (forced BLOCK on slskd & upgrades)
            String configuredMode = settingsRegistry.getString("acquisition.content_check_mode");
            String effectiveMode = (isSlskd || isUpgrade) ? "block" : configuredMode.toLowerCase(Locale.ROOT);
            if (!"off".equals(effectiveMode)) {
                boolean contentOk = verifyContentIdentity(expectedWorkTitle, expectedAuthors, extractedMeta);
                if (!contentOk) {
                    String msg = "Embedded content mismatch: expected '" + expectedWorkTitle + "' but file contains title='"
                            + extractedMeta.getTitle() + "' authors=" + extractedMeta.getAuthors();
                    if ("block".equals(effectiveMode)) {
                        return block("RELEASE", msg + (isSlskd ? " (slskd forced BLOCK)" : isUpgrade ? " (upgrade forced BLOCK)" : ""), tempExtractDir);
                    } else {
                        warnings.add("WARN Content Check: " + msg);
                    }
                }
            }

            return new ValidationResult(true, false, null, null, warnings, validSlotMedia, primaryFormat,
                    extractedMeta, detectedLang, languageCorrected, tempExtractDir);
        } catch (SafeZipExtractor.ZipSecurityException zse) {
            return block("RELEASE", "Archive security violation: " + zse.getMessage(), tempExtractDir);
        } catch (Exception e) {
            return fail("Validation error: " + e.getMessage(), tempExtractDir);
        }
    }

    private String voteAudioLanguage(List<Path> audioFiles, ExtractedMetadata folderMeta) {
        Map<String, Integer> votes = new HashMap<>();
        int limit = Math.min(audioFiles.size(), MAX_AUDIO_TRACKS_LANGUAGE_VOTE);
        for (int i = 0; i < limit; i++) {
            Path track = audioFiles.get(i);
            try {
                FormatSniffer.DetectedFormat fmt = FormatSniffer.sniff(track);
                ExtractedMetadata m = extractionPipeline.extractForFile(track.getParent(), track, fmt, List.of("embedded_tags"));
                String lang = normalizeLang(m.getLanguage());
                if (lang != null) votes.merge(lang, 1, Integer::sum);
            } catch (Exception ignored) {}
        }
        if (!votes.isEmpty()) {
            return votes.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(null);
        }
        return normalizeLang(folderMeta.getLanguage());
    }

    private boolean verifyContentIdentity(String expectedTitle, List<String> expectedAuthors, ExtractedMetadata extracted) {
        if (extracted == null) return true;
        String embTitle = extracted.getTitle();
        if (embTitle == null || embTitle.isBlank()) return true; // no embedded title to contradict

        Set<String> expectedTokens = ReleaseDecisionEngine.extractSignificantTokens(expectedTitle);
        String foldedEmbTitle = TextNormalizer.foldForSearch(embTitle);

        boolean titleOk = expectedTokens.isEmpty() || expectedTokens.stream().anyMatch(foldedEmbTitle::contains);
        if (titleOk) return true;

        // Also allow if embedded author clearly matches expected author AND title shares at least a 4-char stem
        if (expectedAuthors != null && !expectedAuthors.isEmpty() && !extracted.getAuthors().isEmpty()) {
            String foldedEmbAuthors = TextNormalizer.foldForSearch(String.join(" ", extracted.getAuthors()));
            for (String expAuth : expectedAuthors) {
                String foldedExp = TextNormalizer.foldForSearch(expAuth);
                String[] parts = foldedExp.split("\\s+");
                String surname = parts.length > 0 ? parts[parts.length - 1] : "";
                if (surname.length() >= 4 && foldedEmbAuthors.contains(surname)) {
                    // Author matches, check if title isn't completely different (at least 1 token >=3 chars overlap)
                    for (String tok : expectedTokens) {
                        if (foldedEmbTitle.contains(tok)) return true;
                    }
                }
            }
        }
        return false;
    }

    private List<Path> collectCandidateFiles(Path source) throws IOException {
        if (Files.isRegularFile(source)) {
            return List.of(source);
        }
        try (Stream<Path> walk = Files.walk(source, 6)) {
            return walk.filter(Files::isRegularFile).toList();
        }
    }

    private static boolean slotMatches(String requestedSlot, FormatSniffer.MediaSlot detectedSlot) {
        if (requestedSlot == null || requestedSlot.isBlank()) return true;
        return switch (requestedSlot.trim().toUpperCase(Locale.ROOT)) {
            case "AUDIOBOOK" -> detectedSlot == FormatSniffer.MediaSlot.AUDIOBOOK;
            case "COMIC" -> detectedSlot == FormatSniffer.MediaSlot.COMIC;
            default -> detectedSlot == FormatSniffer.MediaSlot.EBOOK;
        };
    }

    public static String normalizeLang(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if (clean.contains("-")) clean = clean.substring(0, clean.indexOf('-'));
        return switch (clean) {
            case "fra", "fre", "french", "français", "francais" -> "fr";
            case "eng", "english" -> "en";
            case "deu", "ger", "german", "deutsch" -> "de";
            case "spa", "spanish", "español", "espanol" -> "es";
            case "ita", "italian", "italiano" -> "it";
            case "por", "portuguese" -> "pt";
            case "jpn", "japanese" -> "ja";
            default -> clean.length() == 2 ? clean : clean.substring(0, Math.min(2, clean.length()));
        };
    }

    private static ValidationResult fail(String reason, Path tempDir) {
        return new ValidationResult(false, false, null, reason, List.of(), List.of(),
                FormatSniffer.DetectedFormat.UNKNOWN, null, null, false, tempDir);
    }

    private static ValidationResult block(String scope, String reason, Path tempDir) {
        return new ValidationResult(false, true, scope, reason, List.of(), List.of(),
                FormatSniffer.DetectedFormat.UNKNOWN, null, null, false, tempDir);
    }
}
