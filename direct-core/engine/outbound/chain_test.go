//go:build with_utls

package outbound

import (
	"context"
	"io"
	"net"
	"strconv"
	"testing"
	"time"
)

func TestTwoRealityHopsTCPAndUDPViaActualFirstHop(t *testing.T) {
	for _, flow := range []string{"", "xtls-rprx-vision"} {
		t.Run(flow, func(t *testing.T) {
			landing := newTestServer(t, flow, nil)
			landingAddr := net.JoinHostPort(landing.cfg.Server, strconv.Itoa(landing.cfg.Port))
			first := newTestServerWithForward(t, flow, nil, landingAddr)
			cfg := landing.cfg
			cfg.Via = "first"
			transport := func(ctx context.Context, network, target string) (net.Conn, error) {
				if target != landingAddr || network != "tcp" {
					t.Fatalf("wrong preceding-hop target %s %s", network, target)
				}
				return Dial(ctx, first.cfg, network, target)
			}
			for _, network := range []string{"tcp", "udp"} {
				ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
				c, err := DialVia(ctx, cfg, network, "target.example:8443", transport)
				if err != nil {
					cancel()
					t.Fatalf("chain %s: %v", network, err)
				}
				_ = c.SetDeadline(time.Now().Add(4 * time.Second))
				if _, err = c.Write([]byte("chain-proof")); err != nil {
					t.Fatal(err)
				}
				want := "chain-proof"
				if network == "udp" {
					want = "udp:" + want
				}
				b := make([]byte, len(want))
				if _, err = io.ReadFull(c, b); err != nil || string(b) != want {
					t.Fatalf("landing echo %q %v", b, err)
				}
				_ = c.Close()
				cancel()
				select {
				case dst := <-first.destinations:
					if dst.String() != landingAddr {
						t.Fatalf("first dialed %v", dst)
					}
				case <-time.After(time.Second):
					t.Fatal("first hop was bypassed")
				}
				select {
				case dst := <-landing.destinations:
					if dst.String() != "target.example:8443" {
						t.Fatalf("landing dialed %v", dst)
					}
				case <-time.After(time.Second):
					t.Fatal("landing missing")
				}
			}
			// Even a reachable landing address cannot be directly dialed from a chained config.
			ctx, cancel := context.WithTimeout(context.Background(), time.Second)
			defer cancel()
			if c, err := Dial(ctx, cfg, "tcp", "target.example:8443"); err == nil {
				c.Close()
				t.Fatal("chained landing direct fallback")
			}
		})
	}
}
