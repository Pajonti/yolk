package eu.pajonti.yolk.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OpenApiContractExportTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("yolk.config-dir", () -> tempDir.toAbsolutePath().toString());
        registry.add("yolk.auth.argon2-memory-kib", () -> 4096);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void exportsOpenApiSpecAndServesScalarUi() throws Exception {
        MvcResult docsRes = mockMvc.perform(get("/api/docs"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(docsRes.getResponse().getForwardedUrl()).isEqualTo("/scalar.html");

        MvcResult specRes = mockMvc.perform(get("/api/openapi.json"))
                .andExpect(status().isOk())
                .andReturn();
        String json = specRes.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode root = objectMapper.readTree(json);

        assertThat(root.path("openapi").asText()).startsWith("3.");
        assertThat(root.path("info").path("title").asText()).contains("Yolk");
        JsonNode paths = root.path("paths");
        assertThat(paths.has("/api/v1/setup")).isTrue();
        assertThat(paths.has("/api/v1/auth/status")).isTrue();
        assertThat(paths.has("/api/v1/auth/login")).isTrue();
        assertThat(paths.has("/api/v1/me")).isTrue();
        assertThat(paths.has("/api/v1/users")).isTrue();
        assertThat(paths.has("/api/v1/settings")).isTrue();
        assertThat(paths.has("/api/v1/system/health")).isTrue();
        assertThat(paths.has("/api/v1/system/backups")).isTrue();
        assertThat(paths.has("/api/v1/system/logs")).isTrue();
        assertThat(paths.has("/api/v1/audit-logs")).isTrue();
        assertThat(paths.has("/health/live")).isTrue();
        assertThat(paths.has("/health/ready")).isTrue();

        Path outFile = Path.of("target/openapi/yolk-openapi.json");
        Files.createDirectories(outFile.getParent());
        String pretty = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        Files.writeString(outFile, pretty + "\n", StandardCharsets.UTF_8);
        assertThat(Files.size(outFile)).isGreaterThan(1000L);
    }
}
