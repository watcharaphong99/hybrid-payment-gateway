package handler

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"time"
	"unicode"

	"github.com/google/uuid"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/config"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/metrics"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/model"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/queue"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/store"
)

const (
	idempotencyTTL       = 300 * time.Second
	maxIdempotencyLen    = 64
	maxBodyBytes         = 1 << 20
	cleanupTimeout       = 3 * time.Second
	sideEffectTimeout    = 10 * time.Second
	headerIdempotencyKey = "Idempotency-Key"
)

// PaymentHandler handles payment HTTP endpoints.
type PaymentHandler struct {
	store    store.IdempotencyStore
	producer queue.PaymentProducer
	cfg      config.Config
	log      *slog.Logger
	metrics  *metrics.Collector
}

// NewPaymentHandler wires dependencies for payment routes.
func NewPaymentHandler(
	st store.IdempotencyStore,
	producer queue.PaymentProducer,
	cfg config.Config,
	log *slog.Logger,
	collector *metrics.Collector,
) *PaymentHandler {
	return &PaymentHandler{
		store:    st,
		producer: producer,
		cfg:      cfg,
		log:      log,
		metrics:  collector,
	}
}

type errorResponse struct {
	Error string `json:"error"`
}

// RegisterRoutes mounts handlers on mux (Go 1.22+ method patterns).
func (h *PaymentHandler) RegisterRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /v1/payments", h.createPayment)
	mux.HandleFunc("GET /healthz", h.healthz)
}

func (h *PaymentHandler) healthz(w http.ResponseWriter, r *http.Request) {
	if err := h.store.Ping(r.Context()); err != nil {
		h.log.Error("healthz redis ping failed", slog.String("error", err.Error()))
		writeJSON(w, http.StatusServiceUnavailable, errorResponse{Error: "redis unavailable"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (h *PaymentHandler) createPayment(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	defer r.Body.Close()
	start := time.Now()
	outcome := "server_error"
	phases := metrics.PaymentPhases{}
	defer func() {
		if h.metrics != nil {
			h.metrics.RecordPayment(outcome, time.Since(start), phases)
		}
	}()

	idemKey := strings.TrimSpace(r.Header.Get(headerIdempotencyKey))
	if idemKey == "" {
		outcome = "client_error"
		writeJSON(w, http.StatusBadRequest, errorResponse{Error: "Idempotency-Key header is required"})
		return
	}
	if len(idemKey) > maxIdempotencyLen {
		outcome = "client_error"
		writeJSON(w, http.StatusBadRequest, errorResponse{Error: "Idempotency-Key must be at most 64 characters"})
		return
	}

	body, err := readLimitedBody(r.Body, maxBodyBytes)
	if err != nil {
		outcome = "client_error"
		writeJSON(w, http.StatusBadRequest, errorResponse{Error: err.Error()})
		return
	}

	var req model.PaymentRequest
	if err := json.Unmarshal(body, &req); err != nil {
		outcome = "client_error"
		writeJSON(w, http.StatusBadRequest, errorResponse{Error: "invalid JSON body"})
		return
	}

	if err := validatePaymentRequest(&req); err != nil {
		outcome = "client_error"
		writeJSON(w, http.StatusBadRequest, errorResponse{Error: err.Error()})
		return
	}

	rateLimitStart := time.Now()
	allowed, err := h.store.AllowPayment(ctx, req.FromAccountID, h.cfg.RateLimitRPS)
	phases.RateLimit = time.Since(rateLimitStart)
	if err != nil {
		h.log.Error("rate limit check failed", slog.String("error", err.Error()))
		outcome = "server_error"
		writeJSON(w, http.StatusServiceUnavailable, errorResponse{Error: "rate limiter unavailable"})
		return
	}
	if !allowed {
		outcome = "rate_limited"
		writeJSON(w, http.StatusTooManyRequests, errorResponse{Error: "rate limit exceeded"})
		return
	}

	transactionID := uuid.NewString()
	terms := model.PaymentTerms(req)

	processingRecord, err := model.IdempotencyRecord{
		Status:        model.StatusProcessing,
		TransactionID: transactionID,
		Payment:       &terms,
	}.Marshal()
	if err != nil {
		h.log.Error("marshal idempotency record", slog.String("error", err.Error()))
		outcome = "server_error"
		writeJSON(w, http.StatusInternalServerError, errorResponse{Error: "internal error"})
		return
	}

	idemStart := time.Now()
	existing, claimed, err := h.store.ClaimIdempotency(ctx, idemKey, processingRecord, idempotencyTTL)
	phases.Idempotency = time.Since(idemStart)
	if err != nil {
		h.log.Error("idempotency claim failed", slog.String("error", err.Error()))
		outcome = "server_error"
		writeJSON(w, http.StatusServiceUnavailable, errorResponse{Error: "idempotency store unavailable"})
		return
	}
	if !claimed {
		outcome = h.respondExistingIdempotency(w, existing, terms)
		return
	}

	msg := model.PaymentMessage{
		TransactionID:  transactionID,
		IdempotencyKey: idemKey,
		FromAccountID:  req.FromAccountID,
		ToAccountID:    req.ToAccountID,
		AmountMinor:    req.AmountMinor,
		Currency:       req.Currency,
	}

	// Side effects after a successful claim must not abort when the client disconnects.
	opCtx, opCancel := context.WithTimeout(context.WithoutCancel(ctx), sideEffectTimeout)
	defer opCancel()

	sqsStart := time.Now()
	if err := h.producer.PublishPayment(opCtx, msg); err != nil {
		h.log.Error("sqs publish failed",
			slog.String("transaction_id", transactionID),
			slog.String("error", err.Error()),
		)
		h.releaseIdempotencyKey(idemKey, processingRecord)
		outcome = "server_error"
		writeJSON(w, http.StatusServiceUnavailable, errorResponse{Error: "message broker unavailable"})
		return
	}
	phases.SqsSend = time.Since(sqsStart)

	markStart := time.Now()
	accepted := model.PaymentResponse{
		TransactionID: transactionID,
		Status:        model.StatusProcessing,
	}

	enqueuedRecord, err := model.IdempotencyRecord{
		Status:        model.StatusEnqueued,
		TransactionID: transactionID,
		Payment:       &terms,
		Response:      &accepted,
	}.Marshal()
	if err != nil {
		h.log.Warn("marshal enqueued idempotency record", slog.String("error", err.Error()))
	} else {
		updated, err := h.store.MarkEnqueued(opCtx, idemKey, processingRecord, enqueuedRecord, idempotencyTTL)
		if err != nil {
			h.log.Warn("update idempotency to enqueued", slog.String("error", err.Error()))
		} else if !updated {
			h.log.Warn("idempotency enqueued update skipped; key no longer owned",
				slog.String("idempotency_key", idemKey),
				slog.String("transaction_id", transactionID),
			)
		}
	}
	phases.Idempotency += time.Since(markStart)

	outcome = "accepted"
	writeJSON(w, http.StatusAccepted, accepted)
}

// respondExistingIdempotency answers a reused key and returns the outcome to record in metrics.
func (h *PaymentHandler) respondExistingIdempotency(w http.ResponseWriter, existing []byte, terms model.PaymentTerms) string {
	rec, err := model.ParseIdempotencyRecord(existing)
	if err != nil {
		writeJSON(w, http.StatusConflict, errorResponse{Error: "idempotency key in use"})
		return "duplicate"
	}
	if rec.ConflictsWith(terms) {
		writeJSON(w, http.StatusUnprocessableEntity, errorResponse{
			Error: "Idempotency-Key was already used for a different payment",
		})
		return "client_error"
	}

	switch rec.Status {
	case model.StatusEnqueued:
		// Queued is not settled: replay the original 202, never a 200.
		writeJSON(w, http.StatusAccepted, model.PaymentResponse{
			TransactionID: rec.TransactionID,
			Status:        model.StatusProcessing,
		})
	case model.StatusCompleted, model.StatusFailed:
		// 200 means the outcome is final; the body says which one it is.
		resp := rec.Response
		if resp == nil {
			resp = &model.PaymentResponse{TransactionID: rec.TransactionID, Status: rec.Status}
		}
		writeJSON(w, http.StatusOK, resp)
	case model.StatusProcessing:
		writeJSON(w, http.StatusConflict, model.PaymentResponse{
			TransactionID: rec.TransactionID,
			Status:        model.StatusProcessing,
		})
	default:
		writeJSON(w, http.StatusConflict, errorResponse{Error: "idempotency key in use"})
	}
	return "duplicate"
}

// releaseIdempotencyKey runs cleanup in a detached context so it survives client disconnect.
func (h *PaymentHandler) releaseIdempotencyKey(idemKey string, expectedProcessing []byte) {
	ctx, cancel := context.WithTimeout(context.Background(), cleanupTimeout)
	defer cancel()
	released, err := h.store.ReleaseIdempotency(ctx, idemKey, expectedProcessing)
	if err != nil {
		h.log.Error("failed to release idempotency key",
			slog.String("idempotency_key", idemKey),
			slog.String("error", err.Error()),
		)
		return
	}
	if !released {
		h.log.Warn("idempotency release skipped; key no longer owned",
			slog.String("idempotency_key", idemKey),
		)
	}
}

func validatePaymentRequest(req *model.PaymentRequest) error {
	req.FromAccountID = strings.TrimSpace(req.FromAccountID)
	req.ToAccountID = strings.TrimSpace(req.ToAccountID)
	req.Currency = strings.TrimSpace(req.Currency)

	if req.FromAccountID == "" {
		return errors.New("from_account_id is required")
	}
	if req.ToAccountID == "" {
		return errors.New("to_account_id is required")
	}
	if req.FromAccountID == req.ToAccountID {
		return errors.New("from_account_id and to_account_id must differ")
	}
	if req.AmountMinor <= 0 {
		return errors.New("amount_minor must be greater than 0")
	}
	if req.Currency == "" {
		req.Currency = "THB"
	}
	if len(req.Currency) != 3 {
		return errors.New("currency must be a 3-letter code")
	}
	for _, r := range req.Currency {
		if !unicode.IsUpper(r) || !unicode.IsLetter(r) {
			return errors.New("currency must be 3-letter uppercase")
		}
	}
	return nil
}

func readLimitedBody(r io.Reader, limit int64) ([]byte, error) {
	lr := io.LimitReader(r, limit+1)
	data, err := io.ReadAll(lr)
	if err != nil {
		return nil, errors.New("failed to read body")
	}
	if int64(len(data)) > limit {
		return nil, errors.New("request body too large")
	}
	return data, nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}
