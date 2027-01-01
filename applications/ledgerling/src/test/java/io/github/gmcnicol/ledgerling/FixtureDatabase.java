package io.github.gmcnicol.ledgerling;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One administrator pool per test cluster. Application connections still use the restricted login. */
final class FixtureDatabase {
    static HikariDataSource pool(PostgreSQLContainer db) {
        var pool = new HikariDataSource();
        pool.setDataSource(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
        pool.setMaximumPoolSize(3);
        return pool;
    }
}
