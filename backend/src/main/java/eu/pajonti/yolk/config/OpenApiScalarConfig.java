package eu.pajonti.yolk.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Configuration
public class OpenApiScalarConfig {

    @Bean
    public OpenAPI yolkOpenApi(YolkProperties properties) {
        return new OpenAPI()
                .info(new Info()
                        .title("Yolk API")
                        .version(properties.version())
                        .description("Unified self-hosted books, comics, audiobooks and podcasts BFF API")
                        .license(new License().name("Apache-2.0").url("https://www.apache.org/licenses/LICENSE-2.0")));
    }

    @Controller
    public static class ScalarDocsController {

        private final boolean enabled;

        public ScalarDocsController(@Value("${springdoc.api-docs.enabled:true}") boolean enabled) {
            this.enabled = enabled;
        }

        @GetMapping("/api/docs")
        public String scalarDocs() {
            if (!enabled) {
                return "forward:/404";
            }
            return "forward:/scalar.html";
        }
    }
}
