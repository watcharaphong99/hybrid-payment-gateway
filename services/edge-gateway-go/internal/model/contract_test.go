package model

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

const contractTxID = "7b0f3f0e-5a55-4f0e-9d0b-0d6f1f1c9a01"

var contractTerms = PaymentTerms{FromAccountID: "acc_001", ToAccountID: "acc_002", AmountMinor: 1000, Currency: "THB"}

func readContract(t *testing.T, name string) []byte {
	t.Helper()
	data, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "contracts", name))
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func assertSameJSON(t *testing.T, got, want []byte) {
	t.Helper()
	var gotValue, wantValue any
	if err := json.Unmarshal(got, &gotValue); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(want, &wantValue); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(gotValue, wantValue) {
		t.Fatalf("json mismatch:\ngot  %s\nwant %s", got, want)
	}
}

// What the edge writes and the ledger reads.
func TestEdgeWritesTheContract(t *testing.T) {
	message, err := json.Marshal(PaymentMessage{
		TransactionID:  contractTxID,
		IdempotencyKey: "contract-key",
		FromAccountID:  "acc_001",
		ToAccountID:    "acc_002",
		AmountMinor:    1000,
		Currency:       "THB",
	})
	if err != nil {
		t.Fatal(err)
	}
	assertSameJSON(t, message, readContract(t, "payment-message.json"))

	record, err := IdempotencyRecord{
		Status:        StatusEnqueued,
		TransactionID: contractTxID,
		Payment:       &contractTerms,
		Response:      &PaymentResponse{TransactionID: contractTxID, Status: StatusProcessing},
	}.Marshal()
	if err != nil {
		t.Fatal(err)
	}
	assertSameJSON(t, record, readContract(t, "idempotency-record.enqueued.json"))
}

// What the ledger writes and the edge replays to clients.
func TestEdgeReadsTheLedgerRecords(t *testing.T) {
	for name, want := range map[string]PaymentResponse{
		"idempotency-record.completed.json": {TransactionID: contractTxID, Status: StatusCompleted},
		"idempotency-record.failed.json":    {TransactionID: contractTxID, Status: StatusFailed, FailureReason: "insufficient funds"},
	} {
		rec, err := ParseIdempotencyRecord(readContract(t, name))
		if err != nil {
			t.Fatal(err)
		}
		if rec.Status != want.Status || rec.Response == nil || *rec.Response != want {
			t.Fatalf("%s: record = %+v, response = %+v", name, rec, rec.Response)
		}
		if rec.Payment == nil || rec.ConflictsWith(contractTerms) {
			t.Fatalf("%s: terms = %+v, want %+v", name, rec.Payment, contractTerms)
		}
		other := contractTerms
		other.AmountMinor++
		if !rec.ConflictsWith(other) {
			t.Fatalf("%s: a different amount must conflict", name)
		}
	}
}

func TestRecordWithoutTermsNeverConflicts(t *testing.T) {
	rec, err := ParseIdempotencyRecord([]byte(`{"status":"ENQUEUED","transaction_id":"old"}`))
	if err != nil {
		t.Fatal(err)
	}
	if rec.ConflictsWith(contractTerms) {
		t.Fatal("a record written before terms were stored must not conflict")
	}
}
