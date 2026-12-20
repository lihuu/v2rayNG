package outbound

import (
	"context"
	"errors"
	"testing"
)

type timeoutError struct{}

func (timeoutError) Error() string   { return "synthetic timeout" }
func (timeoutError) Timeout() bool   { return true }
func (timeoutError) Temporary() bool { return true }

func TestClassifyErrorIsStableAndPrivacySafe(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want string
	}{
		{"nil", nil, "ok"},
		{"vision443", errVisionUDP443, "vision_udp443"},
		{"unsupported", ErrUnsupportedBuild, "unsupported_build"},
		{"cancel", wrapStage("network", context.Canceled), "cancelled"},
		{"timeout", wrapStage("network", context.DeadlineExceeded), "timeout"},
		{"net timeout", timeoutError{}, "timeout"},
		{"config", wrapStage("config", errors.New("secret-uuid")), "config"},
		{"target", wrapStage("target", errTargetNetwork), "target"},
		{"network", wrapStage("network", errors.New("secret-host")), "network"},
		{"tls", wrapStage("tls", errors.New("secret-server")), "tls"},
		{"vless", wrapStage("vless", errors.New("secret-key")), "vless"},
		{"other", errors.New("secret-body"), "other"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := ClassifyError(tc.err)
			if got != tc.want {
				t.Fatalf("ClassifyError(%v) = %q, want %q", tc.err, got, tc.want)
			}
			if tc.err != nil && got != "ok" {
				for _, sensitive := range []string{"secret", "192.0.2", "example"} {
					if contains := len(got) >= len(sensitive); contains && stringsContains(got, sensitive) {
						t.Fatalf("category leaked %q: %q", sensitive, got)
					}
				}
			}
		})
	}
}

func stringsContains(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}
