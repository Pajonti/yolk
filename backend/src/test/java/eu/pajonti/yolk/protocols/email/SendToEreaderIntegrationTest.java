package eu.pajonti.yolk.protocols.email;

import eu.pajonti.yolk.catalog.LibraryService;
import eu.pajonti.yolk.ingestion.LibraryScannerService;
import eu.pajonti.yolk.ingestion.drop.DropFinalizedEvent;
import eu.pajonti.yolk.jooq.tables.ScheduledAutoSends;
import eu.pajonti.yolk.jooq.tables.Works;
import eu.pajonti.yolk.ops.SettingsRegistry;
import eu.pajonti.yolk.security.YolkPrincipal;
import eu.pajonti.yolk.users.UserService;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
class SendToEreaderIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> tempDir.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> tempDir.resolve("books").toString());
        r.add("yolk.ingest-dir", () -> tempDir.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> tempDir.resolve("downloads").toString());
    }

    @Autowired UserService userService;
    @Autowired LibraryService libraryService;
    @Autowired LibraryScannerService scannerService;
    @Autowired EmailProviderService providerService;
    @Autowired SendToEreaderService sendService;
    @Autowired SettingsRegistry settingsRegistry;
    @Autowired ApplicationEventPublisher eventPublisher;
    @Autowired @Qualifier("readDsl") DSLContext readDsl;
    @Autowired @Qualifier("writeDsl") DSLContext writeDsl;

    @Test
    void sendsMimeAttachmentViaEmbeddedSmtpAndDrainsPersistentDelayedAutoSend() throws Exception {
        // 1. Start minimal embedded TCP SMTP server to capture real MIME messages
        List<String> capturedMessages = new CopyOnWriteArrayList<>();
        try (ServerSocket smtpServer = new ServerSocket(0)) {
            int smtpPort = smtpServer.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                while (!smtpServer.isClosed()) {
                    try (Socket sock = smtpServer.accept()) {
                        handleSmtpSession(sock, capturedMessages);
                    } catch (IOException ignored) {}
                }
            });

            // 2. Setup admin, sample EPUB, SMTP provider & Kindle device
            var admin = userService.createRootUser("mailadmin", "Mail Admin", "mail@yolk.local", "MailAdmin12345!");
            YolkPrincipal adminP = userService.toPrincipal(userService.findRecordById(admin.id()).orElseThrow(), null, YolkPrincipal.AuthSource.COOKIE);

            Path booksRoot = tempDir.resolve("books");
            Files.createDirectories(booksRoot);
            createSampleEpub(booksRoot.resolve("Neuromancer.epub"), "Neuromancer", "William Gibson");

            var lib = libraryService.create(new LibraryService.CreateLibraryInput(
                    "Mail Lib", "BOOK", "BOOK_PER_FILE", null, null, null, false, null, null, null, null, null,
                    List.of(new LibraryService.CreateRootInput(booksRoot.toString(), "EBOOK", true)),
                    null
            ));
            scannerService.scanLibrarySync(lib.id(), false, null);
            String workId = readDsl.select(Works.WORKS.ID).from(Works.WORKS)
                    .where(Works.WORKS.TITLE.eq("Neuromancer")).fetchOneInto(String.class);
            assertThat(workId).isNotBlank();

            var provider = providerService.createProvider(adminP, new EmailProviderService.UpsertEmailProviderRequest(
                    "Local Mock SMTP", "SMTP", "127.0.0.1", smtpPort, null, null,
                    "yolk@local.test", false, false, true, true
            ));
            var device = providerService.createDevice(adminP, new EmailProviderService.UpsertEreaderDeviceRequest(
                    provider.id(), "My Kindle", "reader@kindle.test", "KINDLE", "EPUB",
                    "convert", false, true, true, 5
            ));

            // 3. 1-click Send-to-eReader
            var res = sendService.sendWork(adminP, new SendToEreaderService.SendEmailRequest(
                    workId, null, device.id(), null, null, null, null
            ));
            assertThat(res.recipient()).isEqualTo("reader@kindle.test");
            assertThat(res.subject()).isEqualTo("convert");
            assertThat(res.attachmentBytes()).isGreaterThan(100);
            assertThat(capturedMessages).hasSize(1);
            assertThat(capturedMessages.getFirst()).contains("Subject: convert", "Neuromancer.epub");

            // 4. Ad-hoc recipient blocked when email.allow_adhoc_recipient=false
            settingsRegistry.updateBatch(Map.of("email.allow_adhoc_recipient", "false"), "mailadmin");
            assertThrows(ResponseStatusException.class, () -> sendService.sendWork(adminP,
                    new SendToEreaderService.SendEmailRequest(workId, null, null, "adhoc@example.com", null, null, null)));

            // 5. Persistent delayed Auto-Send via DropFinalizedEvent (/ingest/<username>/)
            eventPublisher.publishEvent(new DropFinalizedEvent("drop-1", workId, admin.id()));
            var pending = sendService.listAutoSends(adminP);
            assertThat(pending).hasSize(1);
            assertThat(pending.getFirst().status()).isEqualTo("PENDING");

            // Fast-forward send_after to past and drain queue
            writeDsl.update(ScheduledAutoSends.SCHEDULED_AUTO_SENDS)
                    .set(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.SEND_AFTER, Instant.now().minusSeconds(10).toString())
                    .where(ScheduledAutoSends.SCHEDULED_AUTO_SENDS.ID.eq(pending.getFirst().id()))
                    .execute();

            int drained = sendService.processDueAutoSends();
            assertThat(drained).isEqualTo(1);
            assertThat(capturedMessages).hasSize(2);
            var after = sendService.listAutoSends(adminP);
            assertThat(after.getFirst().status()).isEqualTo("SENT");
            assertThat(after.getFirst().sentAt()).isNotBlank();
            serverThread.interrupt();
        }
    }

    private static void handleSmtpSession(Socket sock, List<String> captured) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true);
        out.println("220 yolk-mock-smtp ESMTP");
        String line;
        boolean inData = false;
        StringBuilder data = new StringBuilder();
        while ((line = in.readLine()) != null) {
            if (inData) {
                if (".".equals(line)) {
                    inData = false;
                    captured.add(data.toString());
                    data.setLength(0);
                    out.println("250 OK queued");
                } else {
                    data.append(line).append("\n");
                }
                continue;
            }
            String upper = line.toUpperCase();
            if (upper.startsWith("EHLO") || upper.startsWith("HELO")) {
                out.println("250-yolk-mock-smtp");
                out.println("250 SIZE 52428800");
            } else if (upper.startsWith("MAIL FROM:") || upper.startsWith("RCPT TO:") || upper.startsWith("RSET") || upper.startsWith("NOOP")) {
                out.println("250 OK");
            } else if (upper.startsWith("DATA")) {
                inData = true;
                out.println("354 End data with <CR><LF>.<CR><LF>");
            } else if (upper.startsWith("QUIT")) {
                out.println("221 Bye");
                break;
            } else {
                out.println("250 OK");
            }
        }
    }

    private static void createSampleEpub(Path target, String title, String author) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target))) {
            putEntry(zos, "mimetype", "application/epub+zip");
            putEntry(zos, "META-INF/container.xml", """
                    <?xml version="1.0"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """);
            putEntry(zos, "OEBPS/content.opf", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>%s</dc:title>
                        <dc:creator>%s</dc:creator>
                      </metadata>
                      <manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="c1"/></spine>
                    </package>
                    """.formatted(title, author));
            putEntry(zos, "OEBPS/c1.xhtml", "<html><body><p>The sky above the port was the color of television.</p></body></html>");
        }
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
