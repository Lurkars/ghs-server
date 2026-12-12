package de.champonthis.ghs.server.util;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.zaxxer.hikari.HikariDataSource;

/**
 * Limits the connection pool of a sqlite database to a single connection, unless
 * {@code spring.datasource.hikari.maximum-pool-size} is set. Sqlite allows only
 * one writer, a transaction which reads and then writes fails with
 * {@code SQLITE_BUSY} instead of waiting while another connection writes.
 */
@Component
public class SqliteDataSourcePostProcessor implements BeanPostProcessor {

	static final String POOL_SIZE_PROPERTY = "spring.datasource.hikari.maximum-pool-size";

	private final Environment environment;

	public SqliteDataSourcePostProcessor(Environment environment) {
		this.environment = environment;
	}

	@Override
	public Object postProcessBeforeInitialization(Object bean, String beanName) {
		if (bean instanceof HikariDataSource dataSource && dataSource.getJdbcUrl() != null
				&& dataSource.getJdbcUrl().startsWith("jdbc:sqlite:")
				&& !Binder.get(environment).bind(POOL_SIZE_PROPERTY, Integer.class).isBound()) {
			dataSource.setMaximumPoolSize(1);
		}
		return bean;
	}

}
