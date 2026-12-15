package com.paymentsaga.orchestrator;

import java.util.stream.Stream;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class OrchestratorApplication {

    /** Named like the other two services' config so that none of them is "application.yml". */
    public static final String CONFIG_NAME = "orchestrator-service";

    public static void main(String[] args) {
        SpringApplication.run(OrchestratorApplication.class, Stream.concat(
                Stream.of("--spring.config.name=" + CONFIG_NAME), Stream.of(args)).toArray(String[]::new));
    }
}
