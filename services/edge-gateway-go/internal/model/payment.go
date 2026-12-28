package model

import "encoding/json"

const (
	// StatusProcessing means the key is claimed but SQS has not confirmed the message.
	StatusProcessing = "PROCESSING"
	// StatusEnqueued means SQS accepted the message; the ledger has not settled it yet.
	StatusEnqueued = "ENQUEUED"
	// StatusCompleted means the ledger settled the payment. The edge never writes it.
	StatusCompleted = "COMPLETED"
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

// IdempotencyRecord is stored in Redis under idem:{key}.
type IdempotencyRecord struct {
	Status        string           `json:"status"`
	TransactionID string           `json:"transaction_id"`
	Response      *PaymentResponse `json:"response,omitempty"`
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
