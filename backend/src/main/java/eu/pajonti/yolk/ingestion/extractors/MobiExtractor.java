package eu.pajonti.yolk.ingestion.extractors;

import eu.pajonti.yolk.shared.HtmlSanitizerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Clean-room native binary parser for MOBI / AZW / AZW3 (PalmDB + Record 0 + MOBI + EXTH headers).
 */
@Component
public class MobiExtractor {

    private static final Logger log = LoggerFactory.getLogger(MobiExtractor.class);

    private final HtmlSanitizerService sanitizer;

    public MobiExtractor(HtmlSanitizerService sanitizer) {
        this.sanitizer = sanitizer;
    }

    public ExtractedMetadata extract(Path mobiPath) {
        ExtractedMetadata meta = new ExtractedMetadata();
        try (RandomAccessFile raf = new RandomAccessFile(mobiPath.toFile(), "r")) {
            long fileLen = raf.length();
            if (fileLen < 120) {
                return meta;
            }

            byte[] pdbHeader = new byte[78];
            raf.readFully(pdbHeader);
            String dbName = readNullTerminated(pdbHeader, 0, 32, StandardCharsets.ISO_8859_1);
            int numRecords = readU16(pdbHeader, 76);
            if (numRecords <= 0 || numRecords > 65535) {
                return meta;
            }

            long[] recordOffsets = new long[numRecords];
            for (int i = 0; i < numRecords; i++) {
                byte[] entry = new byte[8];
                raf.readFully(entry);
                recordOffsets[i] = readU32(entry, 0);
            }

            long rec0Start = recordOffsets[0];
            long rec0End = numRecords > 1 ? recordOffsets[1] : fileLen;
            int rec0Len = (int) Math.min(Math.max(0, rec0End - rec0Start), 1024 * 1024);
            if (rec0Len < 132) {
                meta.setTitle(dbName);
                return meta;
            }

            byte[] rec0 = new byte[rec0Len];
            raf.seek(rec0Start);
            raf.readFully(rec0);

            String mobiMagic = new String(rec0, 16, 4, StandardCharsets.ISO_8859_1);
            if (!"MOBI".equals(mobiMagic)) {
                meta.setTitle(dbName);
                return meta;
            }

            int mobiHeaderLen = (int) readU32(rec0, 20);
            int encoding = (int) readU32(rec0, 28);
            Charset charset = encoding == 65001 ? StandardCharsets.UTF_8 : Charset.forName("Cp1252");

            int fullNameOffset = (int) readU32(rec0, 84);
            int fullNameLen = (int) readU32(rec0, 88);
            if (fullNameOffset > 0 && fullNameLen > 0 && fullNameOffset + fullNameLen <= rec0Len) {
                meta.setTitle(new String(rec0, fullNameOffset, fullNameLen, charset));
            } else {
                meta.setTitle(dbName);
            }

            int firstImageIndex = rec0Len >= 112 ? (int) readU32(rec0, 108) : -1;
            int exthFlags = rec0Len >= 132 ? (int) readU32(rec0, 128) : 0;
            Integer coverOffset = null;

            if ((exthFlags & 0x40) != 0) {
                int exthStart = 16 + mobiHeaderLen;
                if (exthStart + 12 <= rec0Len && "EXTH".equals(new String(rec0, exthStart, 4, StandardCharsets.ISO_8859_1))) {
                    int recordCount = (int) readU32(rec0, exthStart + 8);
                    int pos = exthStart + 12;
                    for (int i = 0; i < recordCount && pos + 8 <= rec0Len; i++) {
                        int type = (int) readU32(rec0, pos);
                        int len = (int) readU32(rec0, pos + 4);
                        if (len < 8 || pos + len > rec0Len) {
                            break;
                        }
                        int dataStart = pos + 8;
                        int dataLen = len - 8;
                        switch (type) {
                            case 100 -> meta.addAuthor(new String(rec0, dataStart, dataLen, charset));
                            case 101 -> meta.setPublisher(new String(rec0, dataStart, dataLen, charset));
                            case 103 -> meta.setDescription(sanitizer.sanitizeDescription(new String(rec0, dataStart, dataLen, charset)));
                            case 104 -> ExtractedMetadata.addIdentifier(meta, new String(rec0, dataStart, dataLen, charset));
                            case 105 -> meta.addCategory(new String(rec0, dataStart, dataLen, charset));
                            case 106 -> meta.setPublishedDate(new String(rec0, dataStart, dataLen, charset));
                            case 113, 504 -> ExtractedMetadata.addIdentifier(meta, new String(rec0, dataStart, dataLen, charset));
                            case 503 -> meta.setTitle(new String(rec0, dataStart, dataLen, charset));
                            case 524 -> meta.setLanguage(new String(rec0, dataStart, dataLen, charset));
                            case 201 -> {
                                if (dataLen == 4) {
                                    coverOffset = (int) readU32(rec0, dataStart);
                                }
                            }
                            default -> {
                                // Ignore unhandled EXTH tags
                            }
                        }
                        pos += len;
                    }
                }
            }

            if (firstImageIndex > 0 && coverOffset != null && coverOffset >= 0) {
                int imgRec = firstImageIndex + coverOffset;
                if (imgRec > 0 && imgRec < numRecords) {
                    long start = recordOffsets[imgRec];
                    long end = (imgRec + 1 < numRecords) ? recordOffsets[imgRec + 1] : fileLen;
                    int imgLen = (int) Math.min(Math.max(0, end - start), 10 * 1024 * 1024);
                    if (imgLen > 64) {
                        byte[] imgBytes = new byte[imgLen];
                        raf.seek(start);
                        raf.readFully(imgBytes);
                        meta.setCoverBytes(imgBytes);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("MOBI extraction warning for {}: {}", mobiPath.getFileName(), e.getMessage());
        }
        return meta;
    }

    private static int readU16(byte[] buf, int off) {
        return ByteBuffer.wrap(buf, off, 2).order(ByteOrder.BIG_ENDIAN).getShort() & 0xFFFF;
    }

    private static long readU32(byte[] buf, int off) {
        return ByteBuffer.wrap(buf, off, 4).order(ByteOrder.BIG_ENDIAN).getInt() & 0xFFFFFFFFL;
    }

    private static String readNullTerminated(byte[] buf, int off, int maxLen, Charset cs) {
        int len = 0;
        while (len < maxLen && buf[off + len] != 0) len++;
        return new String(buf, off, len, cs).replace('_', ' ').trim();
    }
}
