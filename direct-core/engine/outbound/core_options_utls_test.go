//go:build with_utls

package outbound

import (
	"context"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestFragmentRealityBothFlows(t *testing.T) {
	for _, flow := range []string{"", "xtls-rprx-vision"} {
		t.Run(flow, func(t *testing.T) {
			server := newTestServer(t, flow, nil)
			server.cfg.FragmentEnabled = true
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			c, err := Dial(ctx, server.cfg, "tcp", "test.example:443")
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(5 * time.Second))
			if _, err = c.Write([]byte("fragment-echo")); err != nil {
				t.Fatal(err)
			}
			b := make([]byte, 13)
			if _, err = io.ReadFull(c, b); err != nil || string(b) != "fragment-echo" {
				t.Fatalf("echo failed %v", err)
			}
		})
	}
}

func TestMuxPoolThroughReality(t *testing.T) {
	server := newTestServer(t, "", nil)
	server.cfg.FragmentEnabled = true
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	var dials atomic.Int32
	pool, err := NewMuxPool(func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		return DialMuxTransport(ctx, server.cfg)
	}, server.cfg.UUID, "", 8)
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	var wg sync.WaitGroup
	start := make(chan struct{})
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			<-start
			c, err := pool.Dial(ctx, "test.example:443")
			if err != nil {
				t.Error(err)
				return
			}
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(5 * time.Second))
			msg := []byte{byte(10 + i), byte(20 + i)}
			if _, err = c.Write(msg); err != nil {
				t.Error(err)
				return
			}
			b := make([]byte, len(msg))
			if _, err = io.ReadFull(c, b); err != nil || string(b) != string(msg) {
				t.Errorf("echo failed %v", err)
			}
		}(i)
	}
	close(start)
	wg.Wait()
	if dials.Load() != 1 {
		t.Fatalf("expected one REALITY connection, got %d", dials.Load())
	}
}

func TestRealityVisionLiteralIPv4IPv6(t *testing.T) {
	for _, target := range []string{"192.0.2.7:443", "[2001:db8::7]:443"} {
		t.Run(target, func(t *testing.T) {
			server := newTestServer(t, "xtls-rprx-vision", nil)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			c, err := Dial(ctx, server.cfg, "tcp", target)
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(5 * time.Second))
			payload := []byte("ip-target-test")
			if _, err = c.Write(payload); err != nil {
				t.Fatal(err)
			}
			b := make([]byte, len(payload))
			if _, err = io.ReadFull(c, b); err != nil || string(b) != string(payload) {
				t.Fatalf("literal target echo failed %v", err)
			}
			select {
			case dest := <-server.destinations:
				if dest.String() != target {
					t.Fatalf("wrong literal target: %s", dest.String())
				}
			case <-ctx.Done():
				t.Fatal("target not received")
			}
		})
	}
}
