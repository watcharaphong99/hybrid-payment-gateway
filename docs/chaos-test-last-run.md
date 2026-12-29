# Chaos test — last run

Recorded after a clean stack (`make down -v`, `make up`, Terraform apply) and successful `e2e`.

## Command

```bash
POSTGRES_HOST_PORT=15432 TARGET_URL=http://localhost:18080/v1/payments ./loadtest/chaos-test.sh
```

## Outcome

- **PASS** — every accepted payment reconciled (receipts, DLQ, DEBIT/CREDIT pairs, per-account drift).
- **Payments accepted (202):** 8,049
- **Edge while ledger down:** yes (1,072 accepted in 5s after SIGKILL)
- **Total system balance:** `50_000_000` minor units
- **DLQ growth:** 0

## Dashboard capture

Screenshot during post-chaos load: [`assets/dashboard.png`](assets/dashboard.png)

Run id: `chaos-1798519654` (2026-12-29). Full console log on runner: `/tmp/hpg-chaos-final.log`.