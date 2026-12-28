package com.hybridpaymentgateway.ledger.web;

import com.hybridpaymentgateway.ledger.config.HybridProperties;
import com.hybridpaymentgateway.ledger.service.AccountQueryService;
import com.hybridpaymentgateway.ledger.web.dto.AccountDetailResponse;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AccountController {

    private static final long READ_PERMIT_WAIT_SECONDS = 1;

    private final AccountQueryService accounts;
    /** With virtual threads Tomcat no longer caps request concurrency, so reads could take every pool connection. */
    private final Semaphore readPermits;

    public AccountController(AccountQueryService accounts, HybridProperties properties) {
        this.accounts = accounts;
        this.readPermits = new Semaphore(properties.web().maxConcurrentReads());
    }

    @GetMapping("/v1/accounts/{id}")
    public ResponseEntity<AccountDetailResponse> getAccount(
            @PathVariable String id,
            @RequestParam(defaultValue = "20") int entryLimit) throws InterruptedException {
        if (!readPermits.tryAcquire(READ_PERMIT_WAIT_SECONDS, TimeUnit.SECONDS)) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        try {
            return accounts.findAccount(id, Math.clamp(entryLimit, 1, 100))
                    .map(ResponseEntity::ok)
                    .orElseGet(() -> ResponseEntity.notFound().build());
        } finally {
            readPermits.release();
        }
    }
}
