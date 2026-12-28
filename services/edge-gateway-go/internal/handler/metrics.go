package handler

import (
	"net/http"

	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/metrics"
)

// MetricsHandler serves read-only edge telemetry for the ops dashboard.
type MetricsHandler struct {
	collector *metrics.Collector
}

// NewMetricsHandler wires a metrics collector.
func NewMetricsHandler(collector *metrics.Collector) *MetricsHandler {
	return &MetricsHandler{collector: collector}
}

// RegisterRoutes mounts dashboard metrics with CORS enabled.
func (h *MetricsHandler) RegisterRoutes(mux *http.ServeMux) {
	mux.Handle("GET /v1/metrics/dashboard", WithCORS(http.HandlerFunc(h.dashboard)))
}

func (h *MetricsHandler) dashboard(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, h.collector.Snapshot())
}