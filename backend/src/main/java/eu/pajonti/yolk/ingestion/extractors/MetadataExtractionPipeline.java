package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.FormatSniffer;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;

/**
 * Orchestrates local metadata extraction following a library's configured source precedence
 * (sidecar_json, opf_file, embedded_tags, nfo_file, txt_files, folder_structure).
 */
@Service
public class MetadataExtractionPipeline {

    private static final List<String> DEFAULT_PRECEDENCE = List.of(
            "sidecar_json", "opf_file", "embedded_tags", "txt_files", "folder_structure"
    );

    private final EpubExtractor epubExtractor;
    private final MobiExtractor mobiExtractor;
    private final Fb2Extractor fb2Extractor;
    private final PdfExtractor pdfExtractor;
    private final CbxExtractor cbxExtractor;
    private final AudioExtractor audioExtractor;
    private final SidecarAndPathExtractor sidecarAndPathExtractor;

    public MetadataExtractionPipeline(
            EpubExtractor epubExtractor,
            MobiExtractor mobiExtractor,
            Fb2Extractor fb2Extractor,
            PdfExtractor pdfExtractor,
            CbxExtractor cbxExtractor,
            AudioExtractor audioExtractor,
            SidecarAndPathExtractor sidecarAndPathExtractor
    ) {
        this.epubExtractor = epubExtractor;
        this.mobiExtractor = mobiExtractor;
        this.fb2Extractor = fb2Extractor;
        this.pdfExtractor = pdfExtractor;
        this.cbxExtractor = cbxExtractor;
        this.audioExtractor = audioExtractor;
        this.sidecarAndPathExtractor = sidecarAndPathExtractor;
    }

    public ExtractedMetadata extractForFile(
            Path rootDir,
            Path filePath,
            FormatSniffer.DetectedFormat format,
            List<String> precedence
    ) {
        List<String> order = (precedence == null || precedence.isEmpty()) ? DEFAULT_PRECEDENCE : precedence;
        Path sidecarDir = filePath.getParent();
        ExtractedMetadata combined = new ExtractedMetadata();

        for (String source : order) {
            ExtractedMetadata part = switch (source) {
                case "sidecar_json" -> sidecarAndPathExtractor.extractSidecarJson(sidecarDir);
                case "opf_file" -> sidecarAndPathExtractor.extractOpfFile(sidecarDir);
                case "embedded_tags" -> extractEmbeddedSingle(filePath, format);
                case "txt_files", "nfo_file" -> sidecarAndPathExtractor.extractTxtFiles(sidecarDir);
                case "folder_structure" -> sidecarAndPathExtractor.extractFromFolderStructure(rootDir, filePath);
                default -> null;
            };
            combined.mergeMissingFrom(part);
        }

        if (combined.getTitle() == null || combined.getTitle().isBlank()) {
            combined.setTitle(filePath.getFileName().toString());
        }
        return combined;
    }

    public ExtractedMetadata extractForAudioFolder(
            Path rootDir,
            Path folderDir,
            List<Path> audioTracks,
            List<String> precedence
    ) {
        List<String> order = (precedence == null || precedence.isEmpty()) ? DEFAULT_PRECEDENCE : precedence;
        ExtractedMetadata combined = new ExtractedMetadata();

        for (String source : order) {
            ExtractedMetadata part = switch (source) {
                case "sidecar_json" -> sidecarAndPathExtractor.extractSidecarJson(folderDir);
                case "opf_file" -> sidecarAndPathExtractor.extractOpfFile(folderDir);
                case "embedded_tags" -> audioExtractor.extractTracks(audioTracks);
                case "txt_files", "nfo_file" -> sidecarAndPathExtractor.extractTxtFiles(folderDir);
                case "folder_structure" -> sidecarAndPathExtractor.extractFromFolderStructure(rootDir, folderDir);
                default -> null;
            };
            combined.mergeMissingFrom(part);
        }

        if (combined.getTitle() == null || combined.getTitle().isBlank()) {
            combined.setTitle(folderDir.getFileName().toString());
        }
        return combined;
    }

    public ExtractedMetadata extractEmbeddedSingle(Path filePath, FormatSniffer.DetectedFormat format) {
        return switch (format) {
            case EPUB, KEPUB -> epubExtractor.extract(filePath);
            case MOBI, AZW3 -> mobiExtractor.extract(filePath);
            case FB2 -> fb2Extractor.extract(filePath);
            case PDF -> pdfExtractor.extract(filePath);
            case CBZ, CBR, CB7, CBT -> cbxExtractor.extract(filePath, format);
            case M4B, M4A, MP3, FLAC, OPUS, OGG, WAV -> audioExtractor.extractSingle(filePath);
            default -> new ExtractedMetadata();
        };
    }
}
