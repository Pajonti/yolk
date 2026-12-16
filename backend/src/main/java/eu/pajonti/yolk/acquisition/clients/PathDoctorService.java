package eu.pajonti.yolk.acquisition.clients;

import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.jooq.tables.LibraryRoots;
import eu.pajonti.yolk.security.SsrfGuard;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 8-Step Path Doctor diagnosing end-to-end download client connectivity, path remapping,
 * library root permissions, and REAL hardlink capability (Files.createLink + POSIX unix:ino verification).
 */
@Service
public class PathDoctorService {

    private final DownloadClientService clientService;
    private final SsrfGuard ssrfGuard;
    private final YolkProperties properties;
    private final DSLContext readDsl;

    public PathDoctorService(
            DownloadClientService clientService,
            SsrfGuard ssrfGuard,
            YolkProperties properties,
            @Qualifier("readDsl") DSLContext readDsl
    ) {
        this.clientService = clientService;
        this.ssrfGuard = ssrfGuard;
        this.properties = properties;
        this.readDsl = readDsl;
    }

    public record DiagnosticStep(
            int step,
            String code,
            String title,
            String status, // PASS | WARN | FAIL | SKIP
            String detail
    ) {}

    public record PathRemapSuggestion(
            String remotePrefix,
            String localPrefix,
            String reason
    ) {}

    public record PathDoctorReport(
            String clientId,
            String clientName,
            String clientType,
            boolean overallHealthy,
            boolean hardlinkSupported,
            String remoteDownloadDir,
            String resolvedLocalDownloadDir,
            String checkedLibraryRoot,
            List<DiagnosticStep> steps,
            PathRemapSuggestion suggestedRemap
    ) {}

    public PathDoctorReport runDiagnostic(String clientId, String targetLibraryId) {
        DownloadClientAdapter.ClientConfig cfg = clientService.loadConfig(clientId);
        List<DiagnosticStep> steps = new ArrayList<>();

        // Step 1: URL & SSRF Validation
        boolean step1Ok = false;
        try {
            ssrfGuard.validateUri(URI.create(cfg.baseHttpUrl()), SsrfGuard.Policy.SERVICE);
            steps.add(new DiagnosticStep(1, "URL_SSRF", "URL & SSRF policy validation", "PASS",
                    "Endpoint " + cfg.baseHttpUrl() + " allowed under SERVICE policy"));
            step1Ok = true;
        } catch (Exception e) {
            steps.add(new DiagnosticStep(1, "URL_SSRF", "URL & SSRF policy validation", "FAIL", e.getMessage()));
        }

        // Step 2: TCP / Socket Connectivity
        boolean step2Ok = false;
        if (!step1Ok) {
            steps.add(new DiagnosticStep(2, "TCP_CONNECT", "TCP connectivity", "SKIP", "Skipped after SSRF failure"));
        } else {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(cfg.host(), cfg.port()), 5_000);
                steps.add(new DiagnosticStep(2, "TCP_CONNECT", "TCP connectivity", "PASS",
                        "Connected to " + cfg.host() + ":" + cfg.port()));
                step2Ok = true;
            } catch (Exception e) {
                steps.add(new DiagnosticStep(2, "TCP_CONNECT", "TCP connectivity", "FAIL",
                        "Cannot reach " + cfg.host() + ":" + cfg.port() + " — " + e.getMessage()));
            }
        }

        // Step 3: Authentication, API & Version Check
        DownloadClientAdapter.ConnectionTestResult connRes = null;
        String remoteDir = null;
        if (!step2Ok) {
            steps.add(new DiagnosticStep(3, "AUTH_VERSION", "Client authentication & version", "SKIP", "Skipped after TCP failure"));
        } else {
            connRes = clientService.testClient(clientId);
            remoteDir = connRes.remoteDownloadDir();
            if (connRes.ok()) {
                String warnText = connRes.warnings().isEmpty() ? "" : " | Warnings: " + String.join("; ", connRes.warnings());
                steps.add(new DiagnosticStep(3, "AUTH_VERSION", "Client authentication & version",
                        connRes.warnings().isEmpty() ? "PASS" : "WARN",
                        "Authenticated (" + cfg.clientType() + " " + connRes.version() + ")" + warnText));
            } else {
                steps.add(new DiagnosticStep(3, "AUTH_VERSION", "Client authentication & version", "FAIL", connRes.error()));
            }
        }

        // Step 4: path_remap Resolution
        Path defaultLocalDl = Path.of(properties.downloadsDir()).toAbsolutePath().normalize();
        String resolvedLocalStr;
        if (remoteDir != null && !remoteDir.isBlank()) {
            resolvedLocalStr = DownloadClientAdapter.applyPathRemap(remoteDir, cfg.pathRemaps());
            boolean remapped = !resolvedLocalStr.equals(remoteDir);
            steps.add(new DiagnosticStep(4, "PATH_REMAP", "Remote-to-local path remap resolution", "PASS",
                    remapped
                            ? "Remapped '" + remoteDir + "' -> '" + resolvedLocalStr + "'"
                            : "Direct path '" + resolvedLocalStr + "' (no remap rule applied)"));
        } else {
            resolvedLocalStr = defaultLocalDl.toString();
            steps.add(new DiagnosticStep(4, "PATH_REMAP", "Remote-to-local path remap resolution", "WARN",
                    "Client did not report a remote download dir; falling back to Yolk downloadsDir: " + resolvedLocalStr));
        }

        // Step 5: Local Download Directory Readability
        Path localDlPath = Path.of(resolvedLocalStr).toAbsolutePath().normalize();
        boolean dlReadable = Files.isDirectory(localDlPath) && Files.isReadable(localDlPath);
        if (dlReadable) {
            steps.add(new DiagnosticStep(5, "LOCAL_DL_READABLE", "Local downloads directory readable", "PASS",
                    "Directory exists and is readable: " + localDlPath));
        } else {
            steps.add(new DiagnosticStep(5, "LOCAL_DL_READABLE", "Local downloads directory readable", "FAIL",
                    "Directory does not exist or is not readable inside Yolk container: " + localDlPath));
        }

        // Step 6: Target Library Root Writability
        Path targetRoot = resolveTargetLibraryRoot(targetLibraryId);
        boolean libWritable = Files.isDirectory(targetRoot) && Files.isWritable(targetRoot);
        if (libWritable) {
            steps.add(new DiagnosticStep(6, "LIBRARY_WRITABLE", "Target library root writable", "PASS",
                    "Target library root is writable: " + targetRoot));
        } else {
            steps.add(new DiagnosticStep(6, "LIBRARY_WRITABLE", "Target library root writable", "FAIL",
                    "Target library root is not writable or missing: " + targetRoot));
        }

        // Step 7: Real Hardlink Probe (Files.createLink + POSIX unix:ino / unix:dev verification + cleanup)
        boolean hardlinkSupported = false;
        if (!dlReadable || !libWritable || !Files.isWritable(localDlPath)) {
            steps.add(new DiagnosticStep(7, "HARDLINK_PROBE", "Real hardlink probe (same filesystem / inode)", "SKIP",
                    "Skipped because local downloads dir must be writable/readable and library root writable"));
        } else {
            Path srcProbe = localDlPath.resolve(".yolk-hardlink-probe-" + UUID.randomUUID() + ".tmp");
            Path dstProbe = targetRoot.resolve(".yolk-hardlink-probe-" + UUID.randomUUID() + ".tmp");
            try {
                Files.writeString(srcProbe, "yolk-path-doctor-hardlink-probe", StandardCharsets.UTF_8);
                Files.createLink(dstProbe, srcProbe);
                Object srcIno = Files.getAttribute(srcProbe, "unix:ino");
                Object dstIno = Files.getAttribute(dstProbe, "unix:ino");
                Object srcDev = Files.getAttribute(srcProbe, "unix:dev");
                Object dstDev = Files.getAttribute(dstProbe, "unix:dev");
                if (Objects.equals(srcIno, dstIno) && Objects.equals(srcDev, dstDev)) {
                    hardlinkSupported = true;
                    steps.add(new DiagnosticStep(7, "HARDLINK_PROBE", "Real hardlink probe (same filesystem / inode)", "PASS",
                            "Hardlink succeeded with identical inode=" + srcIno + " on device=" + srcDev + " (zero-copy seeding ready)"));
                } else {
                    steps.add(new DiagnosticStep(7, "HARDLINK_PROBE", "Real hardlink probe (same filesystem / inode)", "WARN",
                            "Link created but inodes differed (" + srcIno + " vs " + dstIno + "); Yolk will fall back to copy"));
                }
            } catch (Exception e) {
                steps.add(new DiagnosticStep(7, "HARDLINK_PROBE", "Real hardlink probe (same filesystem / inode)", "WARN",
                        "Hardlink failed (likely different mount points or EXDEV): " + e.getMessage() + " — mount downloads & libraries under a single shared parent volume for zero-copy hardlinks"));
            } finally {
                try { Files.deleteIfExists(dstProbe); } catch (Exception ignored) {}
                try { Files.deleteIfExists(srcProbe); } catch (Exception ignored) {}
            }
        }

        // Step 8: pathRemap Assistant Suggestion
        PathRemapSuggestion suggestion = null;
        if (remoteDir != null && !remoteDir.isBlank() && !dlReadable && Files.isDirectory(defaultLocalDl)) {
            suggestion = new PathRemapSuggestion(
                    remoteDir,
                    defaultLocalDl.toString(),
                    "Client reports '" + remoteDir + "' which is not accessible locally, while Yolk's downloads dir '" + defaultLocalDl + "' exists. Add this pathRemap rule."
            );
            steps.add(new DiagnosticStep(8, "REMAP_ASSISTANT", "Path remap assistant", "WARN", suggestion.reason()));
        } else {
            steps.add(new DiagnosticStep(8, "REMAP_ASSISTANT", "Path remap assistant", "PASS",
                    "No additional pathRemap rule required"));
        }

        boolean healthy = steps.stream().noneMatch(s -> "FAIL".equals(s.status()));
        return new PathDoctorReport(
                cfg.id(), cfg.name(), cfg.clientType(), healthy, hardlinkSupported,
                remoteDir, localDlPath.toString(), targetRoot.toString(), steps, suggestion
        );
    }

    private Path resolveTargetLibraryRoot(String targetLibraryId) {
        if (targetLibraryId != null && !targetLibraryId.isBlank()) {
            String path = readDsl.select(LibraryRoots.LIBRARY_ROOTS.PATH)
                    .from(LibraryRoots.LIBRARY_ROOTS)
                    .where(LibraryRoots.LIBRARY_ROOTS.LIBRARY_ID.eq(targetLibraryId))
                    .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc())
                    .limit(1)
                    .fetchOneInto(String.class);
            if (path != null && !path.isBlank()) {
                return Path.of(path).toAbsolutePath().normalize();
            }
        }
        String firstRoot = readDsl.select(LibraryRoots.LIBRARY_ROOTS.PATH)
                .from(LibraryRoots.LIBRARY_ROOTS)
                .orderBy(LibraryRoots.LIBRARY_ROOTS.IS_DEFAULT.desc())
                .limit(1)
                .fetchOneInto(String.class);
        if (firstRoot != null && !firstRoot.isBlank()) {
            return Path.of(firstRoot).toAbsolutePath().normalize();
        }
        return Path.of(properties.librariesDir()).toAbsolutePath().normalize();
    }
}
