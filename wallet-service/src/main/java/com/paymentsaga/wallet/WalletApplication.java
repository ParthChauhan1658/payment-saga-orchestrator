package com.paymentsaga.wallet;

import java.util.stream.Stream;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class WalletApplication {

    /**
     * Config lives in wallet-service.yml rather than application.yml so that this service can run inside
     * orchestrator-service's tests, where every service's application.yml would share one classpath.
     */
    public static final String CONFIG_NAME = "wallet-service";

    public static void main(String[] args) {
        SpringApplication.run(WalletApplication.class, Stream.concat(
                Stream.of("--spring.config.name=" + CONFIG_NAME), Stream.of(args)).toArray(String[]::new));
    }
}
