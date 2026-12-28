package store

import (
	"context"
	"fmt"
	"time"

	"github.com/redis/go-redis/v9"
)

// IdempotencyStore manages idempotency keys and rate limiting in Redis.
type IdempotencyStore interface {
	Ping(ctx context.Context) error
	ClaimIdempotency(ctx context.Context, key string, value []byte, ttl time.Duration) (existing []byte, claimed bool, err error)
	MarkEnqueued(ctx context.Context, key string, expectedProcessing, enqueued []byte, ttl time.Duration) (bool, error)
	ReleaseIdempotency(ctx context.Context, key string, expectedProcessing []byte) (bool, error)
	AllowPayment(ctx context.Context, fromAccountID string, maxRPS int) (bool, error)
}

// RedisStore implements IdempotencyStore with go-redis.
type RedisStore struct {
	client *redis.Client
}

// NewRedisStore connects to Redis at addr.
func NewRedisStore(addr string) (*RedisStore, error) {
	client := redis.NewClient(&redis.Options{
		Addr:         addr,
		DialTimeout:  3 * time.Second,
		ReadTimeout:  3 * time.Second,
		WriteTimeout: 3 * time.Second,
		PoolTimeout:  4 * time.Second,
	})
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := client.Ping(ctx).Err(); err != nil {
		_ = client.Close()
		return nil, fmt.Errorf("redis ping: %w", err)
	}
	return &RedisStore{client: client}, nil
}

func (s *RedisStore) Close() error {
	return s.client.Close()
}

func (s *RedisStore) Ping(ctx context.Context) error {
	return s.client.Ping(ctx).Err()
}

const idempotencyPrefix = "idem:"

func idempotencyKey(key string) string {
	return idempotencyPrefix + key
}

// claimIdempotencyLua atomically claims a key or returns the existing value.
// If SET NX loses a race to TTL expiry, it retries SET NX once before returning existing.
var claimIdempotencyLua = redis.NewScript(`
if redis.call("SET", KEYS[1], ARGV[1], "NX", "EX", ARGV[2]) then
  return {1}
end
local existing = redis.call("GET", KEYS[1])
if existing == false then
  if redis.call("SET", KEYS[1], ARGV[1], "NX", "EX", ARGV[2]) then
    return {1}
  end
  existing = redis.call("GET", KEYS[1])
  if existing == false then
    return {2}
  end
end
return {0, existing}
`)

// ClaimIdempotency sets the key only if absent (NX) with TTL.
func (s *RedisStore) ClaimIdempotency(ctx context.Context, key string, value []byte, ttl time.Duration) ([]byte, bool, error) {
	redisKey := idempotencyKey(key)
	ttlSec := int64(ttl.Seconds())
	if ttlSec < 1 {
		ttlSec = 1
	}

	raw, err := claimIdempotencyLua.Run(ctx, s.client, []string{redisKey}, value, ttlSec).Result()
	if err != nil {
		return nil, false, err
	}

	parts, ok := raw.([]interface{})
	if !ok || len(parts) < 1 {
		return nil, false, fmt.Errorf("unexpected claim script result: %T", raw)
	}

	flag, ok := parts[0].(int64)
	if !ok {
		return nil, false, fmt.Errorf("unexpected claim flag type: %T", parts[0])
	}

	switch flag {
	case 1:
		return nil, true, nil
	case 2:
		return nil, false, fmt.Errorf("idempotency key vanished during claim")
	case 0:
		if len(parts) < 2 {
			return nil, false, fmt.Errorf("claim script missing existing value")
		}
		existing, ok := parts[1].(string)
		if !ok {
			return nil, false, fmt.Errorf("unexpected existing value type: %T", parts[1])
		}
		return []byte(existing), false, nil
	default:
		return nil, false, fmt.Errorf("unexpected claim flag: %d", flag)
	}
}

// markEnqueuedLua upgrades PROCESSING -> ENQUEUED only when the stored value still matches.
var markEnqueuedLua = redis.NewScript(`
if redis.call("GET", KEYS[1]) == ARGV[1] then
  redis.call("SET", KEYS[1], ARGV[2], "EX", ARGV[3])
  return 1
end
return 0
`)

// MarkEnqueued overwrites the record when it still matches expectedProcessing.
func (s *RedisStore) MarkEnqueued(ctx context.Context, key string, expectedProcessing, enqueued []byte, ttl time.Duration) (bool, error) {
	ttlSec := int64(ttl.Seconds())
	if ttlSec < 1 {
		ttlSec = 1
	}
	updated, err := markEnqueuedLua.Run(ctx, s.client, []string{idempotencyKey(key)}, expectedProcessing, enqueued, ttlSec).Int()
	if err != nil {
		return false, err
	}
	return updated == 1, nil
}

// releaseIdempotencyLua deletes the key only when it still matches the caller's PROCESSING record.
var releaseIdempotencyLua = redis.NewScript(`
if redis.call("GET", KEYS[1]) == ARGV[1] then
  return redis.call("DEL", KEYS[1])
end
return 0
`)

// ReleaseIdempotency removes the idempotency key after a failed enqueue.
func (s *RedisStore) ReleaseIdempotency(ctx context.Context, key string, expectedProcessing []byte) (bool, error) {
	deleted, err := releaseIdempotencyLua.Run(ctx, s.client, []string{idempotencyKey(key)}, expectedProcessing).Int()
	if err != nil {
		return false, err
	}
	return deleted == 1, nil
}

// fixedWindowRateLimitLua implements a per-second fixed window counter.
var fixedWindowRateLimitLua = redis.NewScript(`
local limit = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local current = redis.call("INCR", KEYS[1])
if current == 1 then
  redis.call("EXPIRE", KEYS[1], window)
else
  if redis.call("TTL", KEYS[1]) < 0 then
    redis.call("EXPIRE", KEYS[1], window)
  end
end
if current > limit then
  return 0
end
return 1
`)

// AllowPayment returns false when fromAccountID exceeds maxRPS in the current window.
func (s *RedisStore) AllowPayment(ctx context.Context, fromAccountID string, maxRPS int) (bool, error) {
	key := "ratelimit:payments:" + fromAccountID
	result, err := fixedWindowRateLimitLua.Run(ctx, s.client, []string{key}, maxRPS, 1).Int()
	if err != nil {
		return false, err
	}
	return result == 1, nil
}
