package com.mangle.retailshopapp;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableAsync
@EnableScheduling
public class RetailShopAppApplication {

	private static final Logger logger = LoggerFactory.getLogger(RetailShopAppApplication.class);

	// 30 x 2s = 60s ceiling. Covers the shop-PC boot race where Windows starts this app's
	// service before MySQL has finished InnoDB crash recovery from the last unclean shutdown.
	// Bounded on purpose: if the DB is genuinely down rather than just slow, this gives up and
	// lets Spring Boot's own startup fail with its normal Flyway/Hikari error, which the service
	// wrapper's restart-on-crash then retries indefinitely.
	private static final int MAX_ATTEMPTS = 30;
	private static final long RETRY_DELAY_MS = 2000;

	public static void main(String[] args) {
		waitForDatabase();
		SpringApplication.run(RetailShopAppApplication.class, args);
	}

	// Only `prod` reads DB_URL from the environment (application-prod.properties:4); `local` and
	// `container` hard-code their own JDBC URL in their properties files, so this is a no-op for
	// both and never slows down a developer's or a container gate's startup.
	//
	// Deliberately a throwaway connection, not the app's pool: this checks readiness only. Hikari
	// builds its own pool afterwards during the normal Spring context startup.
	private static void waitForDatabase() {
		String url = System.getenv("DB_URL");
		if (url == null) {
			return;
		}
		String username = System.getenv("DB_USERNAME");
		String password = System.getenv("DB_PASSWORD");

		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			try (Connection connection = DriverManager.getConnection(url, username, password)) {
				logger.info("Database reachable after {} attempt(s)", attempt);
				return;
			} catch (SQLException e) {
				logger.warn("Database not reachable yet (attempt {}/{}): {}", attempt, MAX_ATTEMPTS, e.getMessage());
				if (attempt == MAX_ATTEMPTS) {
					logger.warn("Giving up waiting for the database; proceeding to normal startup, which will fail loudly if it is still unreachable");
					return;
				}
				sleep(RETRY_DELAY_MS);
			}
		}
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

}
