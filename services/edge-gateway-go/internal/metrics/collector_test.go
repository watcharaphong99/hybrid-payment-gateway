package metrics

import (
	"testing"
	"time"
)

func TestCollectorTracksAcceptedThroughput(t *testing.T) {
	c := NewCollector()
	c.RecordPayment("accepted", 12*time.Millisecond, PaymentPhases{
		RateLimit:   1 * time.Millisecond,
		Idempotency: 2 * time.Millisecond,
		SqsSend:     8 * time.Millisecond,
	})
	c.RecordPayment("accepted", 8*time.Millisecond, PaymentPhases{
		RateLimit:   1 * time.Millisecond,
		Idempotency: 2 * time.Millisecond,
		SqsSend:     4 * time.Millisecond,
	})
	c.RecordPayment("rate_limited", 0, PaymentPhases{RateLimit: 1 * time.Millisecond})

	snap := c.Snapshot()
	if snap.Accepted != 2 {
		t.Fatalf("accepted=%d want 2", snap.Accepted)
	}
	if snap.RateLimited != 1 {
		t.Fatalf("rate_limited=%d want 1", snap.RateLimited)
	}
	if snap.EdgeTPS <= 0 {
		t.Fatalf("edge_tps=%v want > 0", snap.EdgeTPS)
	}
	if snap.AvgEnqueueLatencyMs <= 0 {
		t.Fatalf("avg latency=%v want > 0", snap.AvgEnqueueLatencyMs)
	}
	if snap.LatencyBreakdown.AvgSqsSendMs <= 0 {
		t.Fatalf("avg sqs=%v want > 0", snap.LatencyBreakdown.AvgSqsSendMs)
	}
}

func TestSnapshotReportsNoThroughputOnceTrafficStops(t *testing.T) {
	c := NewCollector()
	c.RecordPayment("accepted", 12*time.Millisecond, PaymentPhases{})
	c.windowStart = time.Now().Add(-(ThroughputWindow + time.Second))

	snap := c.Snapshot()
	if snap.EdgeTPS != 0 || snap.AvgEnqueueLatencyMs != 0 {
		t.Fatalf("edge_tps=%v avg_latency=%v, want 0 for an expired window", snap.EdgeTPS, snap.AvgEnqueueLatencyMs)
	}
	if snap.Accepted != 1 {
		t.Fatalf("accepted=%d want 1", snap.Accepted)
	}
}
