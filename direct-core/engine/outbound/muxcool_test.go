package outbound

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/sagernet/sing-vmess/vless"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestMuxRejectVision(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	if _, err := NewMuxCarrier(a, "c726aab1-4c31-4a75-8111-bc629934f3a2", "xtls-rprx-vision", 8); err == nil {
		t.Fatal("ordinary TCP mux must never enable Vision")
	}
}

func TestMuxCoolXrayInterop(t *testing.T) {
	xray := os.Getenv("XRAY_MUX_TEST_BINARY")
	if xray == "" {
		t.Skip("set XRAY_MUX_TEST_BINARY to an official Xray binary")
	}
	const user = "c726aab1-4c31-4a75-8111-bc629934f3a2"
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	xrayAddr := listener.Addr().String()
	xrayPort := listener.Addr().(*net.TCPAddr).Port
	listener.Close()
	config := map[string]any{
		"log":       map[string]any{"loglevel": "debug"},
		"inbounds":  []any{map[string]any{"listen": "127.0.0.1", "port": xrayPort, "protocol": "vless", "settings": map[string]any{"decryption": "none", "clients": []any{map[string]any{"id": user}}}}},
		"outbounds": []any{map[string]any{"protocol": "freedom", "settings": map[string]any{"finalRules": []any{map[string]any{"action": "allow", "network": "tcp", "ip": []string{"127.0.0.1/32"}}}}}},
	}
	raw, _ := json.Marshal(config)
	dir := t.TempDir()
	file := filepath.Join(dir, "xray.json")
	if err := os.WriteFile(file, raw, 0600); err != nil {
		t.Fatal(err)
	}
	logFile := filepath.Join(dir, "xray.log")
	log, err := os.Create(logFile)
	if err != nil {
		t.Fatal(err)
	}
	defer log.Close()
	cmd := exec.Command(xray, "run", "-c", file)
	cmd.Stdout = log
	cmd.Stderr = log
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		if t.Failed() {
			b, _ := os.ReadFile(logFile)
			t.Log(string(b))
		}
	}()
	var dials atomic.Int32
	pool, err := NewMuxPool(func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		var wire net.Conn
		var err error
		for range 50 {
			wire, err = (&net.Dialer{Timeout: 100 * time.Millisecond}).DialContext(ctx, "tcp", xrayAddr)
			if err == nil {
				return wire, nil
			}
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(50 * time.Millisecond):
			}
		}
		return nil, err
	}, user, "", 8)
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()

	// Two distinct destination listeners, each tagged in the response, guarantee
	// the remote is demultiplexing sessions instead of opening one logical stream.
	var listeners []net.Listener
	for i := range 2 {
		l, e := net.Listen("tcp", "127.0.0.1:0")
		if e != nil {
			t.Fatal(e)
		}
		listeners = append(listeners, l)
		defer l.Close()
		go func(idx int, l net.Listener) {
			for {
				c, e := l.Accept()
				if e != nil {
					return
				}
				go func() { defer c.Close(); _, _ = fmt.Fprintf(c, "%d:", idx); _, _ = io.Copy(c, c) }()
			}
		}(i, l)
	}
	var wg sync.WaitGroup
	errs := make(chan error, 8)
	for i := range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			idx := i % 2
			c, err := pool.Dial(context.Background(), listeners[idx].Addr().String())
			if err != nil {
				errs <- err
				return
			}
			defer c.Close()
			_ = c.SetDeadline(time.Now().Add(5 * time.Second))
			tag := make([]byte, 2)
			if _, err := io.ReadFull(c, tag); err != nil {
				errs <- fmt.Errorf("tag: %w", err)
				return
			}
			if string(tag) != fmt.Sprintf("%d:", idx) {
				errs <- fmt.Errorf("crossed session tag %q", tag)
				return
			}
			data := strings.Repeat(fmt.Sprintf("%d/", i), 20000)
			writeDone := make(chan error, 1)
			go func() { _, err := c.Write([]byte(data)); writeDone <- err }()
			reply := make([]byte, len(data))
			if _, err := io.ReadFull(c, reply); err != nil {
				errs <- err
				return
			}
			if <-writeDone != nil || string(reply) != data {
				errs <- fmt.Errorf("corrupted stream %d", i)
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}
	if dials.Load() != 1 {
		t.Fatalf("wanted one actual carrier; got %d", dials.Load())
	}
	if err := pool.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Dial(context.Background(), listeners[0].Addr().String()); err == nil {
		t.Fatal("closed pool accepted new dial")
	}
}

func TestMuxWriteTimeoutRetiresCarrier(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	carrier, err := NewMuxCarrier(a, "c726aab1-4c31-4a75-8111-bc629934f3a2", "", 1)
	if err != nil {
		t.Fatal(err)
	}
	defer carrier.Close()
	consumed := make(chan error, 1)
	go func() {
		_, err := vless.ReadRequest(b)
		if err == nil {
			var size [2]byte
			_, err = io.ReadFull(b, size[:])
			if err == nil {
				_, err = io.CopyN(io.Discard, b, int64(binary.BigEndian.Uint16(size[:])))
			}
		}
		consumed <- err
	}()
	conn, err := carrier.Open(M.ParseSocksaddr("127.0.0.1:80"))
	if err != nil {
		t.Fatal(err)
	}
	if err := <-consumed; err != nil {
		t.Fatal(err)
	}
	// The peer is no longer reading. The logical write deadline must be
	// forwarded to the physical writer, retiring an uncertain partial frame.
	_ = conn.SetWriteDeadline(time.Now().Add(30 * time.Millisecond))
	_, err = conn.Write([]byte("blocked"))
	if !errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatalf("wanted deadline, got %v", err)
	}
	if !carrier.obsolete() {
		t.Fatal("failed carrier remains eligible for reuse")
	}
	if _, err := conn.Write([]byte("again")); err == nil {
		t.Fatal("closed stream accepts write")
	}
}

func TestMuxPoolCloseCancelsCarrierDial(t *testing.T) {
	started := make(chan struct{})
	p, err := NewMuxPool(func(ctx context.Context) (net.Conn, error) {
		close(started)
		<-ctx.Done()
		return nil, ctx.Err()
	}, "c726aab1-4c31-4a75-8111-bc629934f3a2", "", 8)
	if err != nil {
		t.Fatal(err)
	}
	finished := make(chan error, 1)
	go func() { _, err := p.Dial(context.Background(), "127.0.0.1:80"); finished <- err }()
	<-started
	if err := p.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-finished:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("unexpected dial error %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("pool Close did not cancel dial")
	}
}
