package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/config"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/handler"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/metrics"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/queue"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/store"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	slog.SetDefault(log)

	cfg, err := config.Load()
	if err != nil {
		log.Error("config load failed", slog.String("error", err.Error()))
		os.Exit(1)
	}

	redisStore, err := store.NewRedisStore(cfg.RedisAddr)
	if err != nil {
		log.Error("redis connect failed", slog.String("error", err.Error()))
		os.Exit(1)
	}
	defer func() {
		if cerr := redisStore.Close(); cerr != nil {
			log.Error("redis close failed", slog.String("error", cerr.Error()))
		}
	}()

	ctx := context.Background()
	producer, err := queue.NewSQSProducer(ctx, cfg.AWSRegion, cfg.AWSEndpoint, cfg.SQSQueueURL)
	if err != nil {
		log.Error("sqs producer init failed", slog.String("error", err.Error()))
		os.Exit(1)
	}

	mux := http.NewServeMux()
	collector := metrics.NewCollector()
	payments := handler.NewPaymentHandler(redisStore, producer, cfg, log, collector)
	payments.RegisterRoutes(mux)
	handler.NewMetricsHandler(collector).RegisterRoutes(mux)

	srv := &http.Server{
		Addr:              ":" + cfg.Port,
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	go func() {
		log.Info("edge gateway listening", slog.String("addr", srv.Addr))
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Error("server stopped", slog.String("error", err.Error()))
			os.Exit(1)
		}
	}()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)
	<-stop

	log.Info("shutdown signal received")

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.Shutdown(shutdownCtx); err != nil {
		log.Error("graceful shutdown failed", slog.String("error", err.Error()))
		os.Exit(1)
	}
	log.Info("server stopped")
}
