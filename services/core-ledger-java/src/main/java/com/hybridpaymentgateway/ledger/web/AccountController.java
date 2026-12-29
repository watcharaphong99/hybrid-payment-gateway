package com.hybridpaymentgateway.ledger.web;

import com.hybridpaymentgateway.ledger.service.AccountQueryService;
import com.hybridpaymentgateway.ledger.web.dto.AccountDetailResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AccountController {

    private final AccountQueryService accounts;
    private final ReadLimiter readLimiter;

    public AccountController(AccountQueryService accounts, ReadLimiter readLimiter) {
        this.accounts = accounts;
        this.readLimiter = readLimiter;
    }

    @GetMapping("/v1/accounts/{id}")
    public ResponseEntity<AccountDetailResponse> getAccount(
            @PathVariable String id,
            @RequestParam(defaultValue = "20") int entryLimit) throws InterruptedException {
        return readLimiter.read(() -> accounts.findAccount(id, Math.clamp(entryLimit, 1, 100)));
    }
}
