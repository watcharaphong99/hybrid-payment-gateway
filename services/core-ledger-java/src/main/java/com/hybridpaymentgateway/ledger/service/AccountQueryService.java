package com.hybridpaymentgateway.ledger.service;

import com.hybridpaymentgateway.ledger.web.dto.AccountDetailResponse;
import com.hybridpaymentgateway.ledger.web.dto.LedgerEntryView;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountQueryService {

    private final JdbcClient jdbc;

    public AccountQueryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One snapshot for both queries, so the balance always matches the entries returned with it. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Optional<AccountDetailResponse> findAccount(String accountId, int entryLimit) {
        Optional<AccountRow> account = jdbc.sql("""
                        SELECT id, owner_name, balance_minor, currency, version
                        FROM accounts
                        WHERE id = ?
                        """)
                .param(accountId)
                .query((rs, rowNum) -> new AccountRow(
                        rs.getString("id"),
                        rs.getString("owner_name"),
                        rs.getLong("balance_minor"),
                        rs.getString("currency"),
                        rs.getLong("version")))
                .optional();
        if (account.isEmpty()) {
            return Optional.empty();
        }

        List<LedgerEntryView> entries = jdbc.sql("""
                        SELECT id, transaction_id, entry_type, amount_minor, created_at
                        FROM ledger_entries
                        WHERE account_id = ?
                        ORDER BY created_at DESC, id DESC
                        LIMIT ?
                        """)
                .param(accountId)
                .param(entryLimit)
                .query((rs, rowNum) -> new LedgerEntryView(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", java.util.UUID.class),
                        rs.getString("entry_type"),
                        rs.getLong("amount_minor"),
                        rs.getObject("created_at", java.time.OffsetDateTime.class)))
                .list();

        AccountRow row = account.get();
        return Optional.of(new AccountDetailResponse(
                row.id(),
                row.ownerName(),
                row.balanceMinor(),
                row.currency(),
                row.version(),
                entries));
    }

    private record AccountRow(String id, String ownerName, long balanceMinor, String currency, long version) {
    }
}