package com.hybridpaymentgateway.ledger.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class DatabaseProbe {

    private static final Logger log = LoggerFactory.getLogger(DatabaseProbe.class);

    private final JdbcClient jdbc;

    public DatabaseProbe(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isReachable() {
        try {
            jdbc.sql("SELECT 1").query(Integer.class).single();
            return true;
        } catch (DataAccessException ex) {
            log.debug("database probe failed", ex);
            return false;
        }
    }
}
