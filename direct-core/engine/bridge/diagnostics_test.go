package bridge

import (
	"context"
	"errors"
	"net"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestBridgeDiagnosticsDefaultOffAndServeErrorCount(t *testing.T) {
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		return errors.New("secret-target failure")
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer b.Stop()
	defer closeFD(ctrl)

	if got := b.Diagnostics(); got != "" {
		t.Fatalf("diagnostics must default off, got %q", got)
	}
	b.SetDiagnosticsEnabled(true)
	sendTarget(t, ctrl, makeHeader(6, net.ParseIP("192.0.2.99"), 443), syscall.SOCK_STREAM)
	waitCondition(t, 2*time.Second, func() bool {
		return strings.Contains(b.Diagnostics(), "bridge_serve_errors=1")
	})
	diag := b.Diagnostics()
	if !strings.Contains(diag, "bridge_serve_total=1") {
		t.Fatalf("missing serve total: %s", diag)
	}
	if strings.Contains(diag, "192.0.2.99") || strings.Contains(diag, "secret-target") {
		t.Fatalf("diagnostics leaked sensitive data: %s", diag)
	}
	b.SetDiagnosticsEnabled(false)
	if got := b.Diagnostics(); got != "" {
		t.Fatalf("diagnostics did not disable: %q", got)
	}
}

func closeFD(fd int) {
	if fd >= 0 {
		_ = syscall.Close(fd)
	}
}
