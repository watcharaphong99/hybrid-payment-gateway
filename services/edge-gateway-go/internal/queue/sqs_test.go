package queue

import (
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/model"
)

func TestPublishPaymentSendsTheMessage(t *testing.T) {
	want := model.PaymentMessage{
		TransactionID:  "txn-1",
		IdempotencyKey: "key-1",
		FromAccountID:  "acc_001",
		ToAccountID:    "acc_002",
		AmountMinor:    1000,
		Currency:       "THB",
	}
	var target string
	var sent struct{ QueueUrl, MessageBody string }
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		target = r.Header.Get("X-Amz-Target")
		if err := json.NewDecoder(r.Body).Decode(&sent); err != nil {
			t.Errorf("decode request: %v", err)
		}
		// The SDK rejects a response whose checksum does not match what it sent.
		sum := md5.Sum([]byte(sent.MessageBody))
		w.Header().Set("Content-Type", "application/x-amz-json-1.0")
		_ = json.NewEncoder(w).Encode(map[string]string{"MessageId": "1", "MD5OfMessageBody": hex.EncodeToString(sum[:])})
	}))
	defer server.Close()

	queueURL := server.URL + "/000000000000/payment-requests"
	producer, err := NewSQSProducer(context.Background(), "ap-southeast-1", server.URL, queueURL)
	if err != nil {
		t.Fatal(err)
	}
	if err := producer.PublishPayment(context.Background(), want); err != nil {
		t.Fatal(err)
	}

	var got model.PaymentMessage
	if err := json.Unmarshal([]byte(sent.MessageBody), &got); err != nil {
		t.Fatal(err)
	}
	if target != "AmazonSQS.SendMessage" || sent.QueueUrl != queueURL || got != want {
		t.Fatalf("target=%q queue=%q message=%+v", target, sent.QueueUrl, got)
	}
}

// The handler releases the idempotency key on this error, so a rejected send must never look like success.
func TestPublishPaymentReportsRejectedSend(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/x-amz-json-1.0")
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"__type":"com.amazonaws.sqs#QueueDoesNotExist","message":"no such queue"}`))
	}))
	defer server.Close()

	producer, err := NewSQSProducer(context.Background(), "ap-southeast-1", server.URL, server.URL+"/q")
	if err != nil {
		t.Fatal(err)
	}
	if err := producer.PublishPayment(context.Background(), model.PaymentMessage{}); err == nil {
		t.Fatal("expected an error")
	}
}
