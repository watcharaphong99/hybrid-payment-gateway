package model

import "encoding/json"

const (
	// StatusProcessing means the key is claimed but SQS has not confirmed the message.
	StatusProcessing = "PROCESSING"
	// StatusEnqueued means SQS accepted the message; the ledger has not settled it yet.
	StatusEnqueued = "ENQUEUED"
	// StatusCompleted means the ledger settled the payment. The edge never writes it.
	StatusCompleted = "COMPLETED"
	// StatusFailed means the ledger rejected the payment for good. The edge never writes it.
	StatusFailed = "FAILED"
)

// PaymentRequest is the JSON body for POST /v1/payments.
type PaymentRequest struct {
	FromAccountID string `json:"from_account_id"`
	ToAccountID   string `json:"to_account_id"`
	AmountMinor   int64  `json:"amount_minor"`
	Currency      string `json:"currency"`
}

// PaymentResponse is returned to API clients.
type PaymentResponse struct {
	TransactionID string `json:"transaction_id"`
	Status        string `json:"status"`
	FailureReason string `json:"failure_reason,omitempty"`
}

// PaymentMessage is published to SQS for the core ledger consumer.
type PaymentMessage struct {
	TransactionID  string `json:"transaction_id"`
	IdempotencyKey string `json:"idempotency_key"`
	FromAccountID  string `json:"from_account_id"`
	ToAccountID    string `json:"to_account_id"`
	AmountMinor    int64  `json:"amount_minor"`
	Currency       string `json:"currency"`
}

// PaymentTerms is what an idempotency key was first used for. It has the fields of PaymentRequest.
type PaymentTerms struct {
	FromAccountID string `json:"from_account_id"`
	ToAccountID   string `json:"to_account_id"`
	AmountMinor   int64  `json:"amount_minor"`
	Currency      string `json:"currency"`
}

// IdempotencyRecord is stored in Redis under idem:{key}. The ledger overwrites it with the final state,
// so both services are tested against the samples in contracts/.
type IdempotencyRecord struct {
	Status        string           `json:"status"`
	TransactionID string           `json:"transaction_id"`
	Payment       *PaymentTerms    `json:"payment,omitempty"`
	Response      *PaymentResponse `json:"response,omitempty"`
}

// ConflictsWith reports whether the key was first used for a different payment.
// Records written before terms were stored cannot be compared and never conflict.
func (r IdempotencyRecord) ConflictsWith(terms PaymentTerms) bool {
	return r.Payment != nil && *r.Payment != terms
}

func (r IdempotencyRecord) Marshal() ([]byte, error) {
	return json.Marshal(r)
}

func ParseIdempotencyRecord(data []byte) (IdempotencyRecord, error) {
	var rec IdempotencyRecord
	if err := json.Unmarshal(data, &rec); err != nil {
		return IdempotencyRecord{}, err
	}
	return rec, nil
}
