package de.champonthis.ghs.server.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import com.zaxxer.hikari.HikariDataSource;

class SqliteDataSourcePostProcessorTests {

	private static HikariDataSource process(String url, MockEnvironment environment) {
		HikariDataSource dataSource = new HikariDataSource();
		dataSource.setJdbcUrl(url);
		dataSource.setMaximumPoolSize(10);
		new SqliteDataSourcePostProcessor(environment).postProcessBeforeInitialization(dataSource, "dataSource");
		return dataSource;
	}

	@Test
	void sqliteUsesASingleConnection() {
		assertThat(process("jdbc:sqlite:ghs.sqlite", new MockEnvironment()).getMaximumPoolSize()).isEqualTo(1);
	}

	@Test
	void otherDatabasesKeepTheirPool() {
		assertThat(process("jdbc:postgresql://localhost/ghs", new MockEnvironment()).getMaximumPoolSize())
				.isEqualTo(10);
	}

	@Test
	void aConfiguredPoolSizeIsKept() {
		MockEnvironment environment = new MockEnvironment()
				.withProperty(SqliteDataSourcePostProcessor.POOL_SIZE_PROPERTY, "4");
		assertThat(process("jdbc:sqlite:ghs.sqlite", environment).getMaximumPoolSize()).isEqualTo(10);
	}

}
