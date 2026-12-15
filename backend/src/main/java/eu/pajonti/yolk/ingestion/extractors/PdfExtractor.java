package eu.pajonti.yolk.ingestion.extractors;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Calendar;

/**
 * Pure-Java Apache PDFBox 3 extractor (Apache-2.0): metadata, page count & Page 1 cover thumbnail.
 */
@Component
public class PdfExtractor {

    private static final Logger log = LoggerFactory.getLogger(PdfExtractor.class);

    public ExtractedMetadata extract(Path pdfPath) {
        ExtractedMetadata meta = new ExtractedMetadata();
        try (PDDocument doc = Loader.loadPDF(pdfPath.toFile())) {
            int pages = doc.getNumberOfPages();
            meta.setPageCount(pages);

            PDDocumentInformation info = doc.getDocumentInformation();
            if (info != null) {
                meta.setTitle(info.getTitle());
                if (info.getAuthor() != null) {
                    for (String a : ExtractedMetadata.splitCommaValues(info.getAuthor())) {
                        meta.addAuthor(a);
                    }
                }
                meta.setDescription(info.getSubject());
                if (info.getKeywords() != null) {
                    for (String kw : ExtractedMetadata.splitCommaValues(info.getKeywords())) {
                        meta.addTag(kw);
                    }
                }
                Calendar creation = info.getCreationDate();
                if (creation != null) {
                    meta.setPublishedYear(creation.get(Calendar.YEAR));
                }
            }

            if (pages > 0) {
                PDFRenderer renderer = new PDFRenderer(doc);
                BufferedImage page0 = renderer.renderImageWithDPI(0, 120f, ImageType.RGB);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(page0, "jpg", baos);
                meta.setCoverBytes(baos.toByteArray());
            }
        } catch (Exception e) {
            log.debug("PDF extraction warning for {}: {}", pdfPath.getFileName(), e.getMessage());
        }
        return meta;
    }
}
