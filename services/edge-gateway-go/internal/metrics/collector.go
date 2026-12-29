package metrics

import (
	"sync"
	"time"
)

// ThroughputWindow is how long edge TPS and enqueue latency stay visible after the last accepted payment.
const ThroughputWindow = 5 * time.Second

// LatencyBreakdown holds rolling averages for hot-path phases (milliseconds).
type LatencyBreakdown struct {
	Samples          int64   `json:"samples"`
	AvgRateLimitMs   float64 `json:"avg_rate_limit_ms"`
	AvgIdempotencyMs float64 `json:"avg_idempotency_ms"`
	AvgSqsSendMs     float64 `json:"avg_sqs_send_ms"`
}

// Snapshot is the read-only edge telemetry exposed to the dashboard.
type Snapshot struct {
	Timestamp           time.Time        `json:"timestamp"`
	EdgeTPS             float64          `json:"edge_tps"`
	AvgEnqueueLatencyMs float64          `json:"avg_enqueue_latency_ms"`
	LatencyBreakdown    LatencyBreakdown `json:"latency_breakdown"`
	RequestsTotal       int64            `json:"requests_total"`
	Accepted            int64            `json:"accepted"`
	Duplicates          int64            `json:"duplicates"`
	RateLimited         int64            `json:"rate_limited"`
	ClientErrors        int64            `json:"client_errors"`
	ServerErrors        int64            `json:"server_errors"`
}

// Collector tracks edge-gateway request outcomes with a short rolling throughput window.
type Collector struct {
	mu sync.Mutex

	requestsTotal int64
	accepted      int64
	duplicates    int64
	rateLimited   int64
	clientErrors  int64
	serverErrors  int64

	windowStart       time.Time
	windowAccepted    int64
	windowLatencyNano int64

	rateLimitStats   phaseStats
	idempotencyStats phaseStats
	sqsStats         phaseStats
}

type phaseStats struct {
	count   int64
	sumNano int64
}

// NewCollector returns an empty metrics collector safe for concurrent use.
func NewCollector() *Collector {
	return &Collector{windowStart: time.Now()}
}

// PaymentPhases captures per-request timings on the payment hot path.
type PaymentPhases struct {
	RateLimit   time.Duration
	Idempotency time.Duration
	SqsSend     time.Duration
}

// RecordPayment observes one POST /v1/payments attempt.
func (c *Collector) RecordPayment(outcome string, latency time.Duration, phases PaymentPhases) {
	c.mu.Lock()
	defer c.mu.Unlock()

	c.requestsTotal++
	switch outcome {
	case "accepted":
		c.accepted++
		c.addToWindow(latency)
	case "duplicate":
		c.duplicates++
	case "rate_limited":
		c.rateLimited++
	case "client_error":
		c.clientErrors++
	default:
		c.serverErrors++
	}

	if phases.RateLimit > 0 {
		c.rateLimitStats.observe(phases.RateLimit)
	}
	if phases.Idempotency > 0 {
		c.idempotencyStats.observe(phases.Idempotency)
	}
	if phases.SqsSend > 0 {
		c.sqsStats.observe(phases.SqsSend)
	}
}

func (s *phaseStats) observe(d time.Duration) {
	s.count++
	s.sumNano += d.Nanoseconds()
}

func (s phaseStats) avgMs() float64 {
	if s.count == 0 {
		return 0
	}
	return float64(s.sumNano) / float64(s.count) / float64(time.Millisecond)
}

func (c *Collector) addToWindow(latency time.Duration) {
	now := time.Now()
	if now.Sub(c.windowStart) >= ThroughputWindow {
		c.windowStart = now
		c.windowAccepted = 0
		c.windowLatencyNano = 0
	}
	c.windowAccepted++
	c.windowLatencyNano += latency.Nanoseconds()
}

// Snapshot returns a point-in-time view for the metrics endpoint.
func (c *Collector) Snapshot() Snapshot {
	c.mu.Lock()
	defer c.mu.Unlock()

	var edgeTPS, avgMs float64
	elapsed := time.Since(c.windowStart)
	if c.windowAccepted > 0 && elapsed > 0 && elapsed < ThroughputWindow {
		secs := elapsed.Seconds()
		edgeTPS = float64(c.windowAccepted) / secs
		avgMs = float64(c.windowLatencyNano) / float64(c.windowAccepted) / float64(time.Millisecond)
	}

	sampleCount := c.rateLimitStats.count
	if c.idempotencyStats.count > sampleCount {
		sampleCount = c.idempotencyStats.count
	}
	if c.sqsStats.count > sampleCount {
		sampleCount = c.sqsStats.count
	}

	return Snapshot{
		Timestamp:           time.Now().UTC(),
		EdgeTPS:             edgeTPS,
		AvgEnqueueLatencyMs: avgMs,
		LatencyBreakdown: LatencyBreakdown{
			Samples:          sampleCount,
			AvgRateLimitMs:   c.rateLimitStats.avgMs(),
			AvgIdempotencyMs: c.idempotencyStats.avgMs(),
			AvgSqsSendMs:     c.sqsStats.avgMs(),
		},
		RequestsTotal: c.requestsTotal,
		Accepted:      c.accepted,
		Duplicates:    c.duplicates,
		RateLimited:   c.rateLimited,
		ClientErrors:  c.clientErrors,
		ServerErrors:  c.serverErrors,
	}
}