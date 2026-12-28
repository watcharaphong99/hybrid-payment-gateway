package queue

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/aws/aws-sdk-go-v2/service/sqs"
	"github.com/hybrid-payment-gateway/edge-gateway-go/internal/model"
)

const defaultAWSRequestTimeout = 10 * time.Second

// PaymentProducer publishes payment commands to SQS.
type PaymentProducer interface {
	PublishPayment(ctx context.Context, message model.PaymentMessage) error
}

// SQSProducer sends messages to a single queue URL (LocalStack or AWS).
type SQSProducer struct {
	client   *sqs.Client
	queueURL string
}

// NewSQSProducer builds an SQS client with a custom base endpoint for LocalStack.
func NewSQSProducer(ctx context.Context, region, endpoint, queueURL string) (*SQSProducer, error) {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.MaxIdleConns = 200
	transport.MaxIdleConnsPerHost = 200
	transport.MaxConnsPerHost = 200
	transport.IdleConnTimeout = 90 * time.Second

	httpClient := &http.Client{
		Timeout:   defaultAWSRequestTimeout,
		Transport: transport,
	}

	cfg, err := awsconfig.LoadDefaultConfig(ctx,
		awsconfig.WithRegion(region),
		awsconfig.WithCredentialsProvider(credentials.NewStaticCredentialsProvider("test", "test", "")),
		awsconfig.WithHTTPClient(httpClient),
	)
	if err != nil {
		return nil, fmt.Errorf("load aws config: %w", err)
	}

	client := sqs.NewFromConfig(cfg, func(o *sqs.Options) {
		o.BaseEndpoint = aws.String(endpoint)
	})

	return &SQSProducer{
		client:   client,
		queueURL: queueURL,
	}, nil
}

// PublishPayment serializes the message and sends it to the configured queue.
func (p *SQSProducer) PublishPayment(ctx context.Context, message model.PaymentMessage) error {
	body, err := json.Marshal(message)
	if err != nil {
		return fmt.Errorf("marshal payment message: %w", err)
	}

	_, err = p.client.SendMessage(ctx, &sqs.SendMessageInput{
		QueueUrl:    aws.String(p.queueURL),
		MessageBody: aws.String(string(body)),
	})
	if err != nil {
		return fmt.Errorf("sqs send message: %w", err)
	}
	return nil
}
