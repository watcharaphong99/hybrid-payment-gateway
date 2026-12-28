package com.hybridpaymentgateway.ledger;

import com.hybridpaymentgateway.ledger.config.HybridProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(HybridProperties.class)
public class CoreLedgerApplication {

    public static void main(String[] args) {
        SpringApplication.run(CoreLedgerApplication.class, args);
    }
}