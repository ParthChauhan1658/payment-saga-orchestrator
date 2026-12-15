package com.paymentsaga.orchestrator;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.paymentsaga.card.CardApplication;
import com.paymentsaga.wallet.WalletApplication;

/**
 * The real wallet and card services, running in this JVM on random ports against the test database.
 * Started once and shared by every test class; closed when the JVM exits.
 */
final class SagaServices {

    private static SagaServices instance;

    final String walletUrl;
    final String cardUrl;

    private SagaServices(String walletUrl, String cardUrl) {
        this.walletUrl = walletUrl;
        this.cardUrl = cardUrl;
    }

    static synchronized SagaServices get() {
        if (instance == null) {
            ConfigurableApplicationContext wallet = start(WalletApplication.class, WalletApplication.CONFIG_NAME, "wallet");
            ConfigurableApplicationContext card = start(CardApplication.class, CardApplication.CONFIG_NAME, "card");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                card.close();
                wallet.close();
            }));
            instance = new SagaServices(url(wallet), url(card));
        }
        return instance;
    }

    private static ConfigurableApplicationContext start(Class<?> application, String configName, String schema) {
        String dbPort = System.getenv().getOrDefault("SAGA_DB_PORT", "5434");
        return new SpringApplicationBuilder(application)
                .run("--spring.config.name=" + configName,
                        "--server.port=0",
                        "--spring.main.banner-mode=off",
                        "--spring.datasource.url=jdbc:postgresql://localhost:" + dbPort
                                + "/saga_test?currentSchema=" + schema);
    }

    private static String url(ConfigurableApplicationContext context) {
        return "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
    }
}
