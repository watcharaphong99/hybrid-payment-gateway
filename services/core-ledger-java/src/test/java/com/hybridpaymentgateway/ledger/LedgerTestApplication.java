package com.hybridpaymentgateway.ledger;

import com.hybridpaymentgateway.ledger.service.LedgerService;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@SpringBootConfiguration
@EnableAutoConfiguration(
        exclude = {RedisAutoConfiguration.class, RedisRepositoriesAutoConfiguration.class})
@EnableTransactionManagement
public class LedgerTestApplication {

    @Bean
    LedgerService ledgerService(JdbcClient jdbc) {
        return new LedgerService(jdbc);
    }
}