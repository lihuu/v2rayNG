package route

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func parseDiagnostics(t *testing.T, text string) map[string]uint64 {
	t.Helper()
	out := make(map[string]uint64)
	if text == "" {
		return out
	}
	for _, token := range strings.Fields(text) {
		key, value, ok := strings.Cut(token, "=")
		if !ok || key == "" || value == "" {
			t.Fatalf("malformed diagnostic token %q", token)
		}
		for i := 0; i < len(key); i++ {
			c := key[i]
			if !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
				t.Fatalf("unsafe diagnostic key %q", key)
			}
		}
		for i := 0; i < len(value); i++ {
			if value[i] < '0' || value[i] > '9' {
				t.Fatalf("unsafe diagnostic value %q", token)
			}
		}
		if _, exists := out[key]; exists {
			t.Fatalf("duplicate diagnostic key %q", key)
		}
		var n uint64
		for i := 0; i < len(value); i++ {
			n = n*10 + uint64(value[i]-'0')
		}
		out[key] = n
	}
	return out
}

func assertNoSensitiveDiagnostics(t *testing.T, text string, secrets ...string) {
	t.Helper()
	for _, secret := range secrets {
		if secret != "" && strings.Contains(text, secret) {
			t.Fatalf("diagnostics leaked %q: %s", secret, text)
		}
	}
	for _, token := range strings.Fields(text) {
		key, _, ok := strings.Cut(token, "=")
		if !ok {
			t.Fatalf("malformed diagnostic token %q", token)
		}
		for i := 0; i < len(key); i++ {
			c := key[i]
			if !((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
				t.Fatalf("unsafe diagnostic key %q", key)
			}
		}
	}
}

func TestDiagnosticsDefaultOffAndPrivacySafeCounters(t *testing.T) {
	SetDiagnosticsEnabled(false)
	defer SetDiagnosticsEnabled(false)

	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 60))
	rules := `{"domain":"blocked.example","outbound":"reject"}`
	e := mustNew(t, testConfigJSON(1500, mock.addr, 60, testOutbound("secretnode"), rules, "secretnode"))
	if got := e.Diagnostics(); got != "" {
		t.Fatalf("diagnostics must be disabled by default, got %q", got)
	}

	// Disabled mode records nothing even after work.
	if err := e.Serve(context.Background(), "tcp", "blocked.example:80", socketOrNil(t)); err == nil {
		t.Fatal("expected reject error")
	}
	if got := e.Diagnostics(); got != "" {
		t.Fatalf("disabled diagnostics changed: %q", got)
	}

	SetDiagnosticsEnabled(true)

	// DNS outcomes: FakeIP answer, reject, empty HTTPS, malformed.
	for _, query := range [][]byte{
		buildDNSQuery(t, 1, "secret-domain.example", dnsmessage.TypeA),
		buildDNSQuery(t, 2, "blocked.example", dnsmessage.TypeA),
		buildDNSQuery(t, 3, "secret-domain.example", dnsmessage.TypeHTTPS),
		{1, 2, 3},
	} {
		if _, err := e.handleDNSQuery(query); err != nil && len(query) >= 12 {
			t.Fatalf("handleDNSQuery: %v", err)
		}
	}
	// DNS over UDP and TCP transport counters through Serve.
	dnsSrv, dnsCli := socketPair(t, syscall.SOCK_DGRAM)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "udp", "192.0.2.53:53", dnsSrv) }()
	_ = dnsCli.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := dnsCli.Write(buildDNSQuery(t, 4, "secret-domain.example", dnsmessage.TypeA)); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 512)
	if _, err := dnsCli.Read(buf); err != nil {
		t.Fatal(err)
	}
	cancel()
	<-done
	_ = dnsCli.Close()

	// Proxy TCP success through a local loopback target.
	addr, _ := startTCPServer(t, func(c net.Conn) {
		defer c.Close()
		_, _ = io.Copy(c, c)
	})
	var dl captureDialer
	dl.connFn = dialTo(addr)
	e2 := mustNewWithDialer(t, testConfigJSON(1500, mock.addr, 60, testOutbound("secretnode"), "", "secretnode"), dl.dial)
	local, peer := socketPair(t, syscall.SOCK_STREAM)
	tdone := make(chan error, 1)
	go func() { tdone <- e2.Serve(context.Background(), "tcp", "secret-domain.example:443", local) }()
	_ = peer.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := peer.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	reply := make([]byte, 4)
	if _, err := io.ReadFull(peer, reply); err != nil {
		t.Fatal(err)
	}
	_ = peer.Close()
	if err := <-tdone; err != nil {
		t.Fatalf("proxy TCP Serve error: %v", err)
	}
	tcpSnap := e2.Diagnostics()
	tcpDiag := parseDiagnostics(t, tcpSnap)
	if tcpDiag["proxy_tcp_dial_ok"] < 1 || tcpDiag["proxy_tcp_relay_ok"] < 1 {
		t.Fatalf("proxy TCP diagnostics missing: %s", tcpSnap)
	}
	assertNoSensitiveDiagnostics(t, tcpSnap,
		"secret-domain.example", "192.0.2.5", "secretnode", testUUID, testPublicKey)

	// Proxy TCP error classification through an injected dialer.
	dlErr := &captureDialer{connFn: func(cfg, network, target string) (net.Conn, error) {
		return nil, errors.New("secret-target-error")
	}}
	e3 := mustNewWithDialer(t, testConfigJSON(1500, mock.addr, 60, testOutbound("secretnode"), "", "secretnode"), dlErr.dial)
	l3, p3 := net.Pipe()
	_ = p3.Close()
	if err := e3.Serve(context.Background(), "tcp", "secret-domain.example:443", l3); err == nil {
		t.Fatal("expected proxy dial error")
	}
	errSnap := e3.Diagnostics()
	errDiag := parseDiagnostics(t, errSnap)
	if errDiag["proxy_tcp_dial_err"] < 1 || errDiag["proxy_tcp_err_other"] < 1 {
		t.Fatalf("proxy TCP error diagnostics missing: %s", errSnap)
	}
	assertNoSensitiveDiagnostics(t, errSnap,
		"secret-domain.example", "192.0.2.5", "secretnode", testUUID, testPublicKey)

	snap := e.Diagnostics()
	diag := parseDiagnostics(t, snap)
	wantAtLeast := map[string]uint64{
		"dns_fake_answer":  1,
		"dns_refused":      1,
		"dns_empty":        1,
		"dns_format_error": 1,
		"dns_queries_udp":  1,
	}
	for key, min := range wantAtLeast {
		if diag[key] < min {
			t.Fatalf("diagnostic %s = %d, want >= %d; snapshot=%s", key, diag[key], min, snap)
		}
	}
	assertNoSensitiveDiagnostics(t, snap,
		"secret-domain.example", "blocked.example", "192.0.2.5", "secretnode", testUUID, testPublicKey)
}
