//go:build with_utls

package route

import (
	"context"
	"net"
	"syscall"
	"testing"
	"time"

	"v2raynew/engine/outbound"
)

func TestDiagnosticsVisionUDP443RejectAndTCP443Fallback(t *testing.T) {
	SetDiagnosticsEnabled(true)
	defer SetDiagnosticsEnabled(false)

	e := mustNew(t, basicConfig("192.0.2.53:53", 60, ""))
	local, peer := socketPair(t, syscall.SOCK_DGRAM)
	_ = peer.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	err := e.Serve(ctx, "udp", net.JoinHostPort("secret-host.example", "443"), local)
	if err == nil {
		t.Fatal("expected Vision UDP/443 rejection")
	}
	if got := outbound.ClassifyError(err); got != "vision_udp443" {
		t.Fatalf("classification = %q, err=%v", got, err)
	}
	snap := e.Diagnostics()
	diag := parseDiagnostics(t, snap)
	for key, want := range map[string]uint64{
		"route_udp_proxy":            1,
		"proxy_udp_dial_err":         1,
		"proxy_udp_err_vision443":    1,
		"proxy_udp_vision443_reject": 1,
		"route_tcp_proxy":            0,
	} {
		if diag[key] != want {
			t.Fatalf("diagnostic %s = %d, want %d; snapshot=%s", key, diag[key], want, snap)
		}
	}
	assertNoSensitiveDiagnostics(t, snap,
		"secret-host.example", "192.0.2.5", "primary", testUUID, testPublicKey)

	// TCP/443 to the same domain must still dial normally (HTTP/2 fallback path).
	addr, _ := startTCPServer(t, func(c net.Conn) {
		defer c.Close()
		_, _ = c.Write([]byte("ok"))
	})
	var dl captureDialer
	dl.connFn = dialTo(addr)
	e2 := mustNewWithDialer(t, basicConfig("192.0.2.53:53", 60, ""), dl.dial)
	tlocal, tpeer := socketPair(t, syscall.SOCK_STREAM)
	tdone := make(chan error, 1)
	go func() { tdone <- e2.Serve(ctx, "tcp", "secret-host.example:443", tlocal) }()
	_ = tpeer.SetDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 2)
	if _, err := tpeer.Read(buf); err != nil || string(buf) != "ok" {
		t.Fatalf("TCP/443 fallback read = %q, %v", buf, err)
	}
	_ = tpeer.Close()
	if err := <-tdone; err != nil {
		t.Fatalf("TCP/443 fallback Serve error: %v", err)
	}
	calls := dl.callsCopy()
	if len(calls) != 1 || calls[0].network != "tcp" || calls[0].target != "secret-host.example:443" {
		t.Fatalf("unexpected TCP/443 dial calls: %+v", calls)
	}
	diag2 := parseDiagnostics(t, e2.Diagnostics())
	if diag2["proxy_tcp_dial_ok"] != 1 || diag2["proxy_tcp_relay_ok"] != 1 {
		t.Fatalf("TCP/443 diagnostics = %v", diag2)
	}
}
