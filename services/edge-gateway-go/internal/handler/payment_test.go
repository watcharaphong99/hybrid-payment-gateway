package handler

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/config"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/model"
)

type mockStore struct {
	mu sync.Mutex

	pingCalls     int
	allowCalls    int
	claimCalls    int
	enqueuedCalls int
	releaseCalls  int

	enqueuedExpected []byte
	enqueuedValue    []byte

	allowResult bool
	allowErr    error

	claimExisting []byte
	claimOK       bool
	claimErr      error

	enqueuedOK  bool
	enqueuedErr error
	releaseOK   bool
	releaseErr  error
}

func (m *mockStore) Ping(ctx context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.pingCalls++
	return nil
}

func (m *mockStore) AllowPayment(ctx context.Context, fromAccountID string, maxRPS int) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.allowCalls++
	return m.allowResult, m.allowErr
}

func (m *mockStore) ClaimIdempotency(ctx context.Context, key string, value []byte, ttl time.Duration) ([]byte, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.claimCalls++
	if m.claimErr != nil {
		return nil, false, m.claimErr
	}
	if m.claimOK {
		return nil, true, nil
	}
	return m.claimExisting, false, nil
}

func (m *mockStore) MarkEnqueued(ctx context.Context, key string, expectedProcessing, enqueued []byte, ttl time.Duration) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.enqueuedCalls++
	m.enqueuedExpected = bytes.Clone(expectedProcessing)
	m.enqueuedValue = bytes.Clone(enqueued)
	if m.enqueuedErr != nil {
		return false, m.enqueuedErr
	}
	return m.enqueuedOK, nil
}

func (m *mockStore) ReleaseIdempotency(ctx context.Context, key string, expectedProcessing []byte) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.releaseCalls++
	if m.releaseErr != nil {
		return false, m.releaseErr
	}
	return m.releaseOK, nil
}

func (m *mockStore) calls() (allow, claim, enqueued, release int) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.allowCalls, m.claimCalls, m.enqueuedCalls, m.releaseCalls
}

type mockProducer struct {
	mu sync.Mutex

	publishCalls int
	lastMessage  model.PaymentMessage
	publishErr   error
}

func (m *mockProducer) PublishPayment(ctx context.Context, message model.PaymentMessage) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.publishCalls++
	m.lastMessage = message
	return m.publishErr
}

func (m *mockProducer) calls() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.publishCalls
}

func newTestHandler(st *mockStore, prod *mockProducer) *PaymentHandler {
	return NewPaymentHandler(
		st,
		prod,
		config.Config{RateLimitRPS: 100},
		slog.New(slog.NewTextHandler(io.Discard, nil)),
		nil,
	)
}

func postPayment(t *testing.T, h *PaymentHandler, idemKey string, body string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/v1/payments", strings.NewReader(body))
	if idemKey != "" {
		req.Header.Set(headerIdempotencyKey, idemKey)
	}
	rr := httptest.NewRecorder()
	h.createPayment(rr, req)
	return rr
}

func decodeError(t *testing.T, rr *httptest.ResponseRecorder) string {
	t.Helper()
	var er errorResponse
	if err := json.NewDecoder(rr.Body).Decode(&er); err != nil {
		t.Fatalf("decode error body: %v", err)
	}
	return er.Error
}

func decodePaymentResponse(t *testing.T, rr *httptest.ResponseRecorder) model.PaymentResponse {
	t.Helper()
	var resp model.PaymentResponse
	if err := json.NewDecoder(rr.Body).Decode(&resp); err != nil {
		t.Fatalf("decode payment response: %v", err)
	}
	return resp
}

const validPaymentBody = `{"from_account_id":"acc_001","to_account_id":"acc_002","amount_minor":1000,"currency":"THB"}`

func TestCreatePayment(t *testing.T) {
	t.Parallel()

	processingExisting, err := model.IdempotencyRecord{
		Status:        model.StatusProcessing,
		TransactionID: "txn-processing-001",
	}.Marshal()
	if err != nil {
		t.Fatal(err)
	}

	queued := model.PaymentResponse{
		TransactionID: "txn-enqueued-001",
		Status:        model.StatusProcessing,
	}
	enqueuedExisting, err := model.IdempotencyRecord{
		Status:        model.StatusEnqueued,
		TransactionID: queued.TransactionID,
		Response:      &queued,
	}.Marshal()
	if err != nil {
		t.Fatal(err)
	}

	cached := model.PaymentResponse{
		TransactionID: "txn-completed-001",
		Status:        model.StatusCompleted,
	}
	completedExisting, err := model.IdempotencyRecord{
		Status:        model.StatusCompleted,
		TransactionID: cached.TransactionID,
		Response:      &cached,
	}.Marshal()
	if err != nil {
		t.Fatal(err)
	}

	terms := &model.PaymentTerms{FromAccountID: "acc_001", ToAccountID: "acc_002", AmountMinor: 1000, Currency: "THB"}
	rejected := model.PaymentResponse{
		TransactionID: "txn-failed-001",
		Status:        model.StatusFailed,
		FailureReason: "insufficient funds",
	}
	failedExisting, err := model.IdempotencyRecord{
		Status:        model.StatusFailed,
		TransactionID: rejected.TransactionID,
		Payment:       terms,
		Response:      &rejected,
	}.Marshal()
	if err != nil {
		t.Fatal(err)
	}

	tests := []struct {
		name       string
		idemKey    string
		body       string
		prepare    func(st *mockStore, prod *mockProducer)
		wantStatus int
		assert     func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer)
	}{
		{
			name:    "happy path publishes to sqs and returns 202",
			idemKey: "idem-happy-1",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimOK = true
				st.enqueuedOK = true
			},
			wantStatus: http.StatusAccepted,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				resp := decodePaymentResponse(t, rr)
				if resp.Status != model.StatusProcessing {
					t.Fatalf("status = %q, want PROCESSING", resp.Status)
				}
				if resp.TransactionID == "" {
					t.Fatal("expected non-empty transaction_id")
				}

				wantMsg := model.PaymentMessage{
					TransactionID:  resp.TransactionID,
					IdempotencyKey: "idem-happy-1",
					FromAccountID:  "acc_001",
					ToAccountID:    "acc_002",
					AmountMinor:    1000,
					Currency:       "THB",
				}
				if prod.calls() != 1 {
					t.Fatalf("publish calls = %d, want 1", prod.calls())
				}
				if prod.lastMessage != wantMsg {
					t.Fatalf("published message mismatch:\ngot  %+v\nwant %+v", prod.lastMessage, wantMsg)
				}

				allow, claim, enqueued, release := st.calls()
				if allow != 1 || claim != 1 || enqueued != 1 || release != 0 {
					t.Fatalf("store calls allow=%d claim=%d enqueued=%d release=%d", allow, claim, enqueued, release)
				}

				before, err := model.ParseIdempotencyRecord(st.enqueuedExpected)
				if err != nil {
					t.Fatalf("parse expected record: %v", err)
				}
				after, err := model.ParseIdempotencyRecord(st.enqueuedValue)
				if err != nil {
					t.Fatalf("parse stored record: %v", err)
				}
				if before.Status != model.StatusProcessing || after.Status != model.StatusEnqueued {
					t.Fatalf("transition = %s -> %s, want PROCESSING -> ENQUEUED", before.Status, after.Status)
				}
				if before.Payment == nil || *before.Payment != *terms || after.Payment == nil || *after.Payment != *terms {
					t.Fatalf("stored terms = %+v -> %+v, want %+v", before.Payment, after.Payment, *terms)
				}
			},
		},
		{
			name:       "missing idempotency key returns 400 without redis or sqs",
			idemKey:    "",
			body:       validPaymentBody,
			prepare:    func(st *mockStore, prod *mockProducer) {},
			wantStatus: http.StatusBadRequest,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "Idempotency-Key header is required" {
					t.Fatalf("error = %q", got)
				}
				assertNoStoreOrProducer(t, st, prod)
			},
		},
		{
			name:       "zero amount_minor returns 400 without redis or sqs",
			idemKey:    "idem-zero",
			body:       `{"from_account_id":"acc_001","to_account_id":"acc_002","amount_minor":0}`,
			prepare:    func(st *mockStore, prod *mockProducer) {},
			wantStatus: http.StatusBadRequest,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "amount_minor must be greater than 0" {
					t.Fatalf("error = %q", got)
				}
				assertNoStoreOrProducer(t, st, prod)
			},
		},
		{
			name:       "negative amount_minor returns 400 without redis or sqs",
			idemKey:    "idem-neg",
			body:       `{"from_account_id":"acc_001","to_account_id":"acc_002","amount_minor":-50}`,
			prepare:    func(st *mockStore, prod *mockProducer) {},
			wantStatus: http.StatusBadRequest,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "amount_minor must be greater than 0" {
					t.Fatalf("error = %q", got)
				}
				assertNoStoreOrProducer(t, st, prod)
			},
		},
		{
			name:       "same from and to account returns 400 without redis or sqs",
			idemKey:    "idem-same",
			body:       `{"from_account_id":"acc_001","to_account_id":"acc_001","amount_minor":100}`,
			prepare:    func(st *mockStore, prod *mockProducer) {},
			wantStatus: http.StatusBadRequest,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "from_account_id and to_account_id must differ" {
					t.Fatalf("error = %q", got)
				}
				assertNoStoreOrProducer(t, st, prod)
			},
		},
		{
			name:    "rate limit exceeded returns 429",
			idemKey: "idem-rl",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = false
			},
			wantStatus: http.StatusTooManyRequests,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "rate limit exceeded" {
					t.Fatalf("error = %q", got)
				}
				allow, claim, _, release := st.calls()
				if allow != 1 || claim != 0 || release != 0 {
					t.Fatalf("store calls allow=%d claim=%d release=%d", allow, claim, release)
				}
				if prod.calls() != 0 {
					t.Fatalf("publish calls = %d, want 0", prod.calls())
				}
			},
		},
		{
			name:    "duplicate while processing returns 409 without sqs",
			idemKey: "idem-dup-proc",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimExisting = bytes.Clone(processingExisting)
			},
			wantStatus: http.StatusConflict,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				resp := decodePaymentResponse(t, rr)
				if resp.TransactionID != "txn-processing-001" || resp.Status != model.StatusProcessing {
					t.Fatalf("response = %+v", resp)
				}
				if prod.calls() != 0 {
					t.Fatalf("publish calls = %d, want 0", prod.calls())
				}
				_, claim, enqueued, release := st.calls()
				if claim != 1 || enqueued != 0 || release != 0 {
					t.Fatalf("store calls claim=%d enqueued=%d release=%d", claim, enqueued, release)
				}
			},
		},
		{
			name:    "duplicate when enqueued replays 202 without sqs",
			idemKey: "idem-dup-enqueued",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimExisting = bytes.Clone(enqueuedExisting)
			},
			wantStatus: http.StatusAccepted,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				resp := decodePaymentResponse(t, rr)
				if resp != queued {
					t.Fatalf("response = %+v, want %+v", resp, queued)
				}
				if prod.calls() != 0 {
					t.Fatalf("publish calls = %d, want 0", prod.calls())
				}
				_, claim, enqueued, release := st.calls()
				if claim != 1 || enqueued != 0 || release != 0 {
					t.Fatalf("store calls claim=%d enqueued=%d release=%d", claim, enqueued, release)
				}
			},
		},
		{
			name:    "duplicate when completed returns 200 cached without sqs",
			idemKey: "idem-dup-done",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimExisting = bytes.Clone(completedExisting)
			},
			wantStatus: http.StatusOK,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				resp := decodePaymentResponse(t, rr)
				if resp != cached {
					t.Fatalf("response = %+v, want %+v", resp, cached)
				}
				if prod.calls() != 0 {
					t.Fatalf("publish calls = %d, want 0", prod.calls())
				}
				_, claim, enqueued, release := st.calls()
				if claim != 1 || enqueued != 0 || release != 0 {
					t.Fatalf("store calls claim=%d enqueued=%d release=%d", claim, enqueued, release)
				}
			},
		},
		{
			name:    "duplicate when failed returns 200 with the reason",
			idemKey: "idem-dup-failed",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimExisting = bytes.Clone(failedExisting)
			},
			wantStatus: http.StatusOK,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if resp := decodePaymentResponse(t, rr); resp != rejected {
					t.Fatalf("response = %+v, want %+v", resp, rejected)
				}
				if prod.calls() != 0 {
					t.Fatalf("publish calls = %d, want 0", prod.calls())
				}
			},
		},
		{
			name:    "key reused for a different payment returns 422",
			idemKey: "idem-reused",
			body:    `{"from_account_id":"acc_001","to_account_id":"acc_002","amount_minor":9999,"currency":"THB"}`,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimExisting = bytes.Clone(failedExisting)
			},
			wantStatus: http.StatusUnprocessableEntity,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "Idempotency-Key was already used for a different payment" {
					t.Fatalf("error = %q", got)
				}
				if prod.calls() != 0 {
					t.Fatalf("publish calls = %d, want 0", prod.calls())
				}
			},
		},
		{
			name:    "sqs publish failure rolls back idempotency and returns 503",
			idemKey: "idem-sqs-fail",
			body:    validPaymentBody,
			prepare: func(st *mockStore, prod *mockProducer) {
				st.allowResult = true
				st.claimOK = true
				st.releaseOK = true
				prod.publishErr = errors.New("sqs unavailable")
			},
			wantStatus: http.StatusServiceUnavailable,
			assert: func(t *testing.T, rr *httptest.ResponseRecorder, st *mockStore, prod *mockProducer) {
				if got := decodeError(t, rr); got != "message broker unavailable" {
					t.Fatalf("error = %q", got)
				}
				allow, claim, enqueued, release := st.calls()
				if allow != 1 || claim != 1 || enqueued != 0 || release != 1 {
					t.Fatalf("store calls allow=%d claim=%d enqueued=%d release=%d", allow, claim, enqueued, release)
				}
				if prod.calls() != 1 {
					t.Fatalf("publish calls = %d, want 1", prod.calls())
				}
			},
		},
	}

	for _, tt := range tests {
		tt := tt
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()
			st := &mockStore{}
			prod := &mockProducer{}
			if tt.prepare != nil {
				tt.prepare(st, prod)
			}
			h := newTestHandler(st, prod)
			rr := postPayment(t, h, tt.idemKey, tt.body)
			if rr.Code != tt.wantStatus {
				t.Fatalf("status = %d, want %d, body=%s", rr.Code, tt.wantStatus, rr.Body.String())
			}
			if tt.assert != nil {
				tt.assert(t, rr, st, prod)
			}
		})
	}
}

func assertNoStoreOrProducer(t *testing.T, st *mockStore, prod *mockProducer) {
	t.Helper()
	allow, claim, enqueued, release := st.calls()
	if allow != 0 || claim != 0 || enqueued != 0 || release != 0 {
		t.Fatalf("expected no store calls, got allow=%d claim=%d enqueued=%d release=%d", allow, claim, enqueued, release)
	}
	if prod.calls() != 0 {
		t.Fatalf("publish calls = %d, want 0", prod.calls())
	}
}
