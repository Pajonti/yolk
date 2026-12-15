package eu.pajonti.yolk;

import eu.pajonti.yolk.config.PendingRestoreInitializer;
import eu.pajonti.yolk.config.YolkProperties;
import eu.pajonti.yolk.ops.YolkCliRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jooq.autoconfigure.JooqAutoConfiguration;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = {
        DataSourceAutoConfiguration.class,
        FlywayAutoConfiguration.class,
        JooqAutoConfiguration.class,
        UserDetailsServiceAutoConfiguration.class
})
@EnableConfigurationProperties(YolkProperties.class)
@EnableScheduling
public class YolkApplication {

    public static void main(String[] args) {
        Integer cliExit = YolkCliRunner.tryHandleCli(args);
        if (cliExit != null) {
            System.exit(cliExit);
            return;
        }
        SpringApplication app = new SpringApplication(YolkApplication.class);
        app.addInitializers(new PendingRestoreInitializer());
        app.run(args);
    }
}
