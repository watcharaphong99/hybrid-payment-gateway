package store

import (
	"context"
	"fmt"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/wait"
)

// The guarantees under test live in Lua, so they are only meaningful against a real Redis.
var testStore *RedisStore

func TestMain(m *testing.M) {
	os.Exit(run(m))
}

func run(m *testing.M) int {
	ctx := context.Background()
	container, err := testcontainers.GenericContainer(ctx, testcontainers.GenericContainerRequest{
		ContainerRequest: testcontainers.ContainerRequest{
			Image:        "redis:7-alpine",
			ExposedPorts: []string{"6379/tcp"},
			WaitingFor:   wait.ForListeningPort("6379/tcp"),
		},
		Started: true,
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "start redis (is Docker running?):", err)
		return 1
	}
	defer func() { _ = container.Terminate(ctx) }()

	addr, err := container.Endpoint(ctx, "")
	if err != nil {
		fmt.Fprintln(os.Stderr, "redis endpoint:", err)
		return 1
	}
	testStore, err = NewRedisStore(addr)
	if err != nil {
		fmt.Fprintln(os.Stderr, "connect redis:", err)
		return 1
	}
	defer testStore.Close()
	return m.Run()
}

func TestConcurrentClaimsHaveOneWinner(t *testing.T) {
	ctx := context.Background()
	var winners atomic.Int32
	var wg sync.WaitGroup
	for i := range 50 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			existing, claimed, err := testStore.ClaimIdempotency(ctx, t.Name(), []byte(fmt.Sprint(i)), time.Minute)
			if err != nil {
				t.Error(err)
			}
			if claimed {
				winners.Add(1)
			} else if len(existing) == 0 {
				t.Error("a losing claim must return the existing record")
			}
		}()
	}
	wg.Wait()
	if winners.Load() != 1 {
		t.Fatalf("winners = %d, want 1", winners.Load())
	}
}

func TestClaimExpires(t *testing.T) {
	ctx := context.Background()
	mustClaim(t, "first", time.Second)
	ttl, err := testStore.client.TTL(ctx, idempotencyKey(t.Name())).Result()
	if err != nil || ttl <= 0 || ttl > time.Second {
		t.Fatalf("ttl = %v, err = %v", ttl, err)
	}
	time.Sleep(1100 * time.Millisecond)
	mustClaim(t, "second", time.Second)
}

func TestMarkEnqueuedOnlyReplacesTheCallersRecord(t *testing.T) {
	ctx := context.Background()
	mustClaim(t, "processing", time.Minute)

	if updated, err := testStore.MarkEnqueued(ctx, t.Name(), []byte("other"), []byte("enqueued"), time.Minute); err != nil || updated {
		t.Fatalf("foreign record: updated = %v, err = %v", updated, err)
	}
	if updated, err := testStore.MarkEnqueued(ctx, t.Name(), []byte("processing"), []byte("enqueued"), time.Minute); err != nil || !updated {
		t.Fatalf("own record: updated = %v, err = %v", updated, err)
	}
	assertStored(t, "enqueued")
}

// The ledger can settle a payment before the edge marks it enqueued. The final state must survive.
func TestLateUpdatesDoNotOverwriteTheFinalState(t *testing.T) {
	ctx := context.Background()
	mustClaim(t, "processing", time.Minute)
	if err := testStore.client.Set(ctx, idempotencyKey(t.Name()), "completed", time.Minute).Err(); err != nil {
		t.Fatal(err)
	}

	if updated, err := testStore.MarkEnqueued(ctx, t.Name(), []byte("processing"), []byte("enqueued"), time.Minute); err != nil || updated {
		t.Fatalf("mark enqueued: updated = %v, err = %v", updated, err)
	}
	if released, err := testStore.ReleaseIdempotency(ctx, t.Name(), []byte("processing")); err != nil || released {
		t.Fatalf("release: released = %v, err = %v", released, err)
	}
	assertStored(t, "completed")
}

func TestReleaseLetsTheClientRetry(t *testing.T) {
	mustClaim(t, "processing", time.Minute)
	if released, err := testStore.ReleaseIdempotency(context.Background(), t.Name(), []byte("processing")); err != nil || !released {
		t.Fatalf("released = %v, err = %v", released, err)
	}
	mustClaim(t, "retry", time.Minute)
}

func TestRateLimitIsPerAccountAndResets(t *testing.T) {
	account := t.Name()
	for i := range 3 {
		if !allow(t, account, 3) {
			t.Fatalf("request %d was limited, want allowed", i+1)
		}
	}
	if allow(t, account, 3) {
		t.Fatal("request over the limit was allowed")
	}
	if !allow(t, account+"-other", 3) {
		t.Fatal("another account must not be limited")
	}
	time.Sleep(1100 * time.Millisecond)
	if !allow(t, account, 3) {
		t.Fatal("the limit must reset after the window")
	}
}

func mustClaim(t *testing.T, value string, ttl time.Duration) {
	t.Helper()
	existing, claimed, err := testStore.ClaimIdempotency(context.Background(), t.Name(), []byte(value), ttl)
	if err != nil || !claimed {
		t.Fatalf("claim: claimed = %v, existing = %q, err = %v", claimed, existing, err)
	}
}

func assertStored(t *testing.T, want string) {
	t.Helper()
	got, err := testStore.client.Get(context.Background(), idempotencyKey(t.Name())).Result()
	if err != nil || got != want {
		t.Fatalf("stored = %q, err = %v, want %q", got, err, want)
	}
}

func allow(t *testing.T, account string, limit int) bool {
	t.Helper()
	allowed, err := testStore.AllowPayment(context.Background(), account, limit)
	if err != nil {
		t.Fatal(err)
	}
	return allowed
}
