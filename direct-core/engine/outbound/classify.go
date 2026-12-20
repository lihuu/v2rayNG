package outbound

import (
	"context"
	"errors"
	"net"
)

// stageError wraps a dial failure with a non-sensitive protocol stage name.
// The original error remains available through Unwrap.
type stageError struct {
	stage string
	err   error
}

func (e *stageError) Error() string { return e.err.Error() }
func (e *stageError) Unwrap() error { return e.err }

func wrapStage(stage string, err error) error {
	if err == nil {
		return nil
	}
	return &stageError{stage: stage, err: err}
}

// ClassifyError maps a dial error to a fixed, privacy-safe category. It never
// includes endpoints, credentials, or raw error text.
func ClassifyError(err error) string {
	if err == nil {
		return "ok"
	}
	if errors.Is(err, errVisionUDP443) {
		return "vision_udp443"
	}
	if errors.Is(err, ErrUnsupportedBuild) {
		return "unsupported_build"
	}
	if errors.Is(err, context.Canceled) {
		return "cancelled"
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "timeout"
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return "timeout"
	}
	if errors.Is(err, errOutboundConfig) {
		return "config"
	}
	if errors.Is(err, errOutboundTarget) ||
		errors.Is(err, errTargetNetwork) ||
		errors.Is(err, errTargetFormat) ||
		errors.Is(err, errTargetPort) ||
		errors.Is(err, errTargetHost) ||
		errors.Is(err, errDatagramTooLarge) {
		return "target"
	}
	var se *stageError
	if errors.As(err, &se) {
		return se.stage
	}
	return "other"
}
