package route

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"io"
	"net"
	"testing"
	"time"
)

func captureSniffTLSHello(t *testing.T, host string) []byte {
	t.Helper()
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	client := tls.Client(a, &tls.Config{ServerName: host, InsecureSkipVerify: true})
	done := make(chan error, 1)
	go func() { done <- client.Handshake() }()
	_ = b.SetReadDeadline(time.Now().Add(time.Second))
	h := make([]byte, 5)
	if _, err := io.ReadFull(b, h); err != nil {
		t.Fatal(err)
	}
	p := make([]byte, int(binary.BigEndian.Uint16(h[3:5])))
	if _, err := io.ReadFull(b, p); err != nil {
		t.Fatal(err)
	}
	_ = b.Close()
	<-done
	return append(h, p...)
}

func runSniffReplay(t *testing.T, data []byte, stride int, limit int, expected string) {
	t.Helper()
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	done := make(chan error, 1)
	go func() {
		for start := 0; start < len(data); start += stride {
			end := min(start+stride, len(data))
			if _, err := a.Write(data[start:end]); err != nil {
				done <- err
				return
			}
		}
		done <- a.Close()
	}()
	got, replay := sniffTCP(context.Background(), b, time.Second, limit)
	if got != expected {
		t.Fatalf("domain = %q; want %q", got, expected)
	}
	all, err := io.ReadAll(replay)
	if err != nil || !bytes.Equal(all, data) {
		t.Fatalf("replay: got %d bytes of %d, error %v", len(all), len(data), err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestSniffHTTPReplay(t *testing.T) {
	data := []byte("POST /test HTTP/1.1\r\nHost: Example.COM:8080\r\nContent-Length: 6\r\n\r\nabcdef")
	runSniffReplay(t, data, 1, 16384, "example.com")
	runSniffReplay(t, data, len(data), 16384, "example.com")
	runSniffReplay(t, data, len(data), 16, "")
	runSniffReplay(t, []byte("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"), 8, 16384, "")
	runSniffReplay(t, []byte("GET / HTTP/1.1\r\nHost: a.test\r\nHost: b.test\r\n\r\n"), 8, 16384, "")
	runSniffReplay(t, []byte("SSH-2.0-test\r\n"), 1, 16384, "")
}

func TestSniffTLSReplay(t *testing.T) {
	data := captureSniffTLSHello(t, "Sniff.Example")
	runSniffReplay(t, data, 7, 16384, "sniff.example")
	// Split a real TLS ClientHello into two distinct TLS records, in addition
	// to independently fragmenting those records at the TCP read boundary.
	payload := data[5:]
	record := func(p []byte) []byte {
		h := append([]byte(nil), data[:5]...)
		binary.BigEndian.PutUint16(h[3:5], uint16(len(p)))
		return append(h, p...)
	}
	fragmented := append(record(payload[:3]), record(payload[3:])...)
	runSniffReplay(t, fragmented, 5, 16384, "sniff.example")
	runSniffReplay(t, data, 7, 16, "")
	runSniffReplay(t, captureSniffTLSHello(t, ""), 7, 16384, "")
	runSniffReplay(t, []byte{22, 3, 3, 0, 4, 2, 0, 0, 0}, 2, 16384, "")
}

func TestSniffTimeoutAndReplay(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	const prefix = "GET / HTTP/1.1\r\nHost:"
	const suffix = " delayed.test\r\n\r\n"
	go func() { _, _ = io.WriteString(a, prefix) }()
	start := time.Now()
	got, replay := sniffTCP(context.Background(), b, 30*time.Millisecond, 16384)
	if got != "" || time.Since(start) > 500*time.Millisecond {
		t.Fatalf("unexpected timeout: %q in %s", got, time.Since(start))
	}
	// Sniff must clear its deadline so the later connection works normally.
	go func() {
		time.Sleep(35 * time.Millisecond)
		_, _ = io.WriteString(a, suffix)
		_ = a.Close()
	}()
	all, err := io.ReadAll(replay)
	if err != nil || string(all) != prefix+suffix {
		t.Fatalf("replay = %q, %v", all, err)
	}
}

func TestSniffCancellation(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		time.Sleep(20 * time.Millisecond)
		cancel()
	}()
	start := time.Now()
	got, replay := sniffTCP(ctx, b, time.Second, 16384)
	if got != "" || replay != b || time.Since(start) > 500*time.Millisecond {
		t.Fatal("sniff didn't abort before timeout")
	}
}
