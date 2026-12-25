package com.sofiauni.sqlanalyzer.demo.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Endpoints for load tests. Plain JDBC instead of JPA, so one request can produce events as fast
 * as the database answers.
 */
@Service
public class LoadService {

    private static final int SEEDED_ORDERS = 12;

    private final JdbcTemplate jdbcTemplate;

    public LoadService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Runs {@code queries} single-row lookups on one connection, so one request produces that many
     * analyzer events (and an N+1 detection).
     *
     * @return the number of rows found
     */
    @Transactional(readOnly = true)
    public int flood(int queries) {
        int found = 0;
        for (int i = 0; i < queries; i++) {
            found += jdbcTemplate.queryForList("SELECT id FROM orders WHERE id = ?", Long.class,
                    (long) (i % SEEDED_ORDERS) + 1).size();
        }
        return found;
    }

    /** One query that takes {@code millis} in the database: LONG_RUNNING_QUERY material. */
    public void slow(int millis) {
        jdbcTemplate.queryForList("SELECT pg_sleep(?)", millis / 1000.0);
    }
}
