package eu.pajonti.yolk.acquisition.clients;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class DownloadClientsAndPathDoctorIntegrationTest {

    static final Path TEMP_ROOT;

    static {
        try {
            TEMP_ROOT = Files.createTempDirectory("yolk-phase2-clients-");
            Files.createDirectories(TEMP_ROOT.resolve("downloads"));
            Files.createDirectories(TEMP_ROOT.resolve("libraries"));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("yolk.config-dir", () -> TEMP_ROOT.resolve("config").toString());
        r.add("yolk.libraries-dir", () -> TEMP_ROOT.resolve("libraries").toString());
        r.add("yolk.ingest-dir", () -> TEMP_ROOT.resolve("ingest").toString());
        r.add("yolk.downloads-dir", () -> TEMP_ROOT.resolve("downloads").toString());
        r.add("yolk.cache-dir", () -> TEMP_ROOT.resolve("cache").toString());
        r.add("yolk.allow-loopback-services", () -> "true");
    }

    @Autowired DownloadClientService clientService;
    @Autowired PathDoctorService pathDoctorService;

    @Test
    void testsQbitTransmissionNzbgetSlskdAndPathDoctorHardlinkProbe() throws Exception {
        String localDlDir = TEMP_ROOT.resolve("downloads").toAbsolutePath().toString();
        AtomicReference<String> qbitAddForm = new AtomicReference<>("");
        AtomicBoolean txIssued409 = new AtomicBoolean(false);
        AtomicReference<String> slskdVer = new AtomicReference<>("0.26.3");

        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        // 1. Mock qBittorrent (cookie SID auth + preferences save_path + torrents/add)
        http.createContext("/qbit/api/v2/auth/login", ex -> {
            ex.getResponseHeaders().add("Set-Cookie", "SID=test-sid-123; Path=/");
            byte[] b = "Ok.".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.createContext("/qbit/api/v2/app/version", ex -> {
            if (!"SID=test-sid-123".equals(ex.getRequestHeaders().getFirst("Cookie"))) {
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            byte[] b = "v5.0.3".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.createContext("/qbit/api/v2/app/preferences", ex -> {
            byte[] b = ("{\"save_path\":\"/remote-dl\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.createContext("/qbit/api/v2/torrents/add", ex -> {
            qbitAddForm.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = "Ok.".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });

        // 2. Mock Transmission (409 X-Transmission-Session-Id handshake)
        http.createContext("/tx/transmission/rpc", ex -> {
            String sid = ex.getRequestHeaders().getFirst("X-Transmission-Session-Id");
            if (!"tx-token-999".equals(sid)) {
                txIssued409.set(true);
                ex.getResponseHeaders().add("X-Transmission-Session-Id", "tx-token-999");
                ex.sendResponseHeaders(409, -1);
                ex.close();
                return;
            }
            byte[] b = """
                    {"result":"success","arguments":{"version":"4.0.6","download-dir":"/remote-tx"}}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });

        // 3. Mock NZBGet (missing UnrarCmd triggers warning)
        http.createContext("/nzb/jsonrpc", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp = body.contains("\"version\"")
                    ? "{\"version\":\"1.1\",\"result\":\"24.3\"}"
                    : "{\"version\":\"1.1\",\"result\":[{\"Name\":\"DestDir\",\"Value\":\"/downloads\"},{\"Name\":\"UnrarCmd\",\"Value\":\"\"}]}";
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });

        // 4. Mock slskd (>= 0.26.0 check + search)
        http.createContext("/slskd/api/v0/application", ex -> {
            byte[] b = ("{\"version\":{\"current\":\"" + slskdVer.get() + "\"}}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        http.createContext("/slskd/api/v0/options", ex -> {
            byte[] b = "{\"directories\":{\"downloads\":\"/downloads/slskd\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });

        http.start();
        try {
            int port = http.getAddress().getPort();

            // qBittorrent with pathRemap (/remote-dl -> local TEMP_ROOT/downloads) => 8-step Path Doctor passes real hardlink probe!
            var qbit = clientService.createClient(new DownloadClientService.UpsertDownloadClientInput(
                    "qBit-Mock", "QBITTORRENT", "127.0.0.1", port, false, "/qbit", "admin", "secret", null,
                    "yolk-ebooks", "yolk-audiobooks", "yolk-comics", true, true, true, false, 10,
                    List.of(new DownloadClientAdapter.PathRemapRule("/remote-dl", localDlDir)), true
            ));
            var doctor = pathDoctorService.runDiagnostic(qbit.id(), null);
            assertThat(doctor.overallHealthy()).isTrue();
            assertThat(doctor.hardlinkSupported()).isTrue();
            assertThat(doctor.steps()).hasSize(8);
            assertThat(doctor.steps()).anyMatch(s -> s.code().equals("HARDLINK_PROBE") && s.status().equals("PASS") && s.detail().contains("inode="));

            // Test qBittorrent enqueue passes seedRatioLimit & seedTimeMinutes
            var qbitCfg = clientService.loadConfig(qbit.id());
            clientService.getAdapter("QBITTORRENT").enqueue(qbitCfg, new DownloadClientAdapter.EnqueueRequest(
                    "http://127.0.0.1/file.torrent", "Dune", "aaaa1111bbbb2222cccc3333dddd4444eeee5555",
                    "yolk-ebooks", 2.5, 4320, null, null
            ));
            assertThat(qbitAddForm.get()).contains("ratioLimit=2.5").contains("seedingTimeLimit=4320");

            // Transmission without pathRemap => 409 session negotiation works AND Path Doctor Step 8 suggests remap!
            var tx = clientService.createClient(new DownloadClientService.UpsertDownloadClientInput(
                    "Tx-Mock", "TRANSMISSION", "127.0.0.1", port, false, "/tx", "user", "pass", null,
                    null, null, null, true, true, true, false, 20, List.of(), true
            ));
            var txDoctor = pathDoctorService.runDiagnostic(tx.id(), null);
            assertThat(txIssued409.get()).isTrue();
            assertThat(txDoctor.steps()).anyMatch(s -> s.code().equals("AUTH_VERSION") && s.status().equals("PASS"));
            assertThat(txDoctor.suggestedRemap()).isNotNull();
            assertThat(txDoctor.suggestedRemap().remotePrefix()).isEqualTo("/remote-tx");
            assertThat(txDoctor.suggestedRemap().localPrefix()).isEqualTo(localDlDir);

            // NZBGet warns when UnrarCmd is missing
            var nzb = clientService.createClient(new DownloadClientService.UpsertDownloadClientInput(
                    "NZB-Mock", "NZBGET", "127.0.0.1", port, false, "/nzb", "nzbget", "pass", null,
                    null, null, null, true, true, true, false, 30, List.of(), true
            ));
            var nzbTest = clientService.testClient(nzb.id());
            assertThat(nzbTest.ok()).isTrue();
            assertThat(nzbTest.warnings()).anyMatch(w -> w.contains("UnrarCmd"));

            // slskd version >= 0.26.0 check, NEVER auto-selected, and enforces 200-file / 10 GiB hard caps
            var slskd = clientService.createClient(new DownloadClientService.UpsertDownloadClientInput(
                    "Slskd-Mock", "SLSKD", "127.0.0.1", port, false, "/slskd", null, null, "slskd-key",
                    null, null, null, true, true, true, false, 1, List.of(), true
            ));
            assertThat(clientService.testClient(slskd.id()).ok()).isTrue();
            assertThat(clientService.selectClientForGrab(null, "SOULSEEK", "EBOOK", false)).isEmpty();
            assertThat(clientService.selectClientForGrab(null, "SOULSEEK", "EBOOK", true)).isPresent();

            // Old slskd < 0.26.0 rejected
            slskdVer.set("0.25.9");
            assertThat(clientService.testClient(slskd.id()).ok()).isFalse();

            // Hard cap > 200 files rejected
            List<DownloadClientAdapter.SlskdTransferFile> tooMany = new ArrayList<>();
            for (int i = 0; i < 201; i++) {
                tooMany.add(new DownloadClientAdapter.SlskdTransferFile("f" + i + ".mp3", 1000));
            }
            var slskdCfg = clientService.loadConfig(slskd.id());
            assertThatThrownBy(() -> clientService.getAdapter("SLSKD").enqueue(slskdCfg,
                    new DownloadClientAdapter.EnqueueRequest(null, "Album", null, null, null, null, "peer1", tooMany)))
                    .hasMessageContaining("max 200 files");
        } finally {
            http.stop(0);
        }
    }

    @Test
    void nativeTcpScgiRTorrentFramingWorksWithoutExternalLibraries() throws Exception {
        AtomicReference<String> receivedScgi = new AtomicReference<>("");
        try (ServerSocket scgiServer = new ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            int port = scgiServer.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket s = scgiServer.accept()) {
                        InputStream in = s.getInputStream();
                        String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        if (i == 0) receivedScgi.set(raw);
                        String xml = raw.contains("directory.default")
                                ? "<?xml version=\"1.0\"?><methodResponse><params><param><value><string>/downloads</string></value></param></params></methodResponse>"
                                : "<?xml version=\"1.0\"?><methodResponse><params><param><value><string>0.9.8</string></value></param></params></methodResponse>";
                        String httpResp = "Status: 200 OK\r\nContent-Type: text/xml\r\n\r\n" + xml;
                        OutputStream out = s.getOutputStream();
                        out.write(httpResp.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });

            var rt = clientService.createClient(new DownloadClientService.UpsertDownloadClientInput(
                    "rTorrent-SCGI", "RTORRENT", "127.0.0.1", port, false, "scgi://", null, null, null,
                    null, null, null, true, true, true, false, 40, List.of(), true
            ));
            var test = clientService.testClient(rt.id());
            serverThread.join(2_000);

            assertThat(test.ok()).isTrue();
            assertThat(test.version()).isEqualTo("0.9.8");
            assertThat(test.remoteDownloadDir()).isEqualTo("/downloads");
            assertThat(receivedScgi.get()).contains("CONTENT_LENGTH\u0000").contains("SCGI\u00001\u0000").contains("system.client_version");
        }
    }
}
