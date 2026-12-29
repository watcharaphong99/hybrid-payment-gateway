package config

import (
	"fmt"
	"os"
	"strconv"
	"strings"
)

// Config holds runtime settings loaded from environment variables.
type Config struct {
	Port         string
	RedisAddr    string
	AWSEndpoint  string
	AWSRegion    string
	SQSQueueURL  string
	RateLimitRPS int
}

// Load reads configuration from the environment with documented defaults.
func Load() (Config, error) {
	cfg := Config{
		Port:        getenv("PORT", "18080"),
		RedisAddr:   getenv("REDIS_ADDR", "localhost:6379"),
		AWSEndpoint: getenv("AWS_ENDPOINT", "http://localhost:4566"),
		AWSRegion:   getenv("AWS_REGION", "ap-southeast-1"),
		SQSQueueURL: strings.TrimSpace(os.Getenv("SQS_QUEUE_URL")),
	}

	limit, err := strconv.Atoi(getenv("RATE_LIMIT_RPS", "100"))
	if err != nil || limit < 1 {
		return Config{}, fmt.Errorf("RATE_LIMIT_RPS must be a positive integer")
	}
	cfg.RateLimitRPS = limit

	if cfg.SQSQueueURL == "" {
		return Config{}, fmt.Errorf("SQS_QUEUE_URL is required")
	}

	return cfg, nil
}

func getenv(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}
