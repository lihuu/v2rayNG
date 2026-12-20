package route

import (
	"context"
	"errors"
	"io"
	"net"
	"strconv"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func startTCPServer(t *testing.T, handle func(net.Conn)) (string, func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen TCP: %v", err)
	}
	done := make(chan struct{})
	var conns []net.Conn
	go func() {
		defer close(done)
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			conns = append(conns, c)
			go handle(c)
		}
	}()
	stop := func() {
		_ = ln.Close()
		<-done
		for _, c := range conns {
			_ = c.Close()
		}
	}
	t.Cleanup(stop)
	return ln.Addr().String(), stop
}

func TestServeTCPProxyHalfCloseAndServerFirst(t *testing.T) {
	var dialer captureDialer
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 9}, 60))

	// Half-close: client writes, half-closes, then reads the server's tail.
	addr, _ := startTCPServer(t, func(c net.Conn) {
		defer c.Close()
		data, err := io.ReadAll(c)
		if err != nil {
			return
		}
		_, _ = c.Write(append([]byte("reply:"), data...))
	})
	dialer.connFn = dialTo(addr)
	e := mustNewWithDialer(t, basicConfig(mock.addr, 60, ""), dialer.dial)

	local, peer := socketPair(t, syscall.SOCK_STREAM)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "tcp", "video.example.cn:443", local) }()

	if _, err := peer.Write([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	cw, ok := peer.(interface{ CloseWrite() error })
	if !ok {
		t.Fatal("test socket lacks CloseWrite")
	}
	if err := cw.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	_ = peer.SetReadDeadline(time.Now().Add(3 * time.Second))
	got, err := io.ReadAll(peer)
	if err != nil {
		t.Fatalf("read after half-close: %v", err)
	}
	if string(got) != "reply:hello" {
		t.Fatalf("got %q, want reply:hello", got)
	}
	if err := <-done; err != nil {
		t.Fatalf("Serve returned error: %v", err)
	}
	_ = peer.Close()
	calls := dialer.callsCopy()
	if len(calls) != 1 || calls[0].outbound != "primary" || calls[0].network != "tcp" || calls[0].target != "video.example.cn:443" {
		t.Fatalf("unexpected dial calls: %+v", calls)
	}
	if mock.queries.Load() != 0 {
		t.Fatalf("proxy connection leaked DNS query to upstream")
	}

	// Server-first: remote banner arrives before the client writes anything.
	addr2, _ := startTCPServer(t, func(c net.Conn) {
		defer c.Close()
		_, _ = c.Write([]byte("banner"))
		buf := make([]byte, 4)
		if _, err := io.ReadFull(c, buf); err != nil {
			return
		}
		_, _ = c.Write([]byte("pong"))
	})
	dialer2 := &captureDialer{connFn: dialTo(addr2)}
	e2 := mustNewWithDialer(t, basicConfig(mock.addr, 60, ""), dialer2.dial)
	local2, peer2 := socketPair(t, syscall.SOCK_STREAM)
	done2 := make(chan error, 1)
	go func() { done2 <- e2.Serve(ctx, "tcp", "server.example.cn:80", local2) }()
	_ = peer2.SetReadDeadline(time.Now().Add(3 * time.Second))
	banner := make([]byte, 6)
	if _, err := io.ReadFull(peer2, banner); err != nil || string(banner) != "banner" {
		t.Fatalf("server-first banner = %q, %v", banner, err)
	}
	if _, err := peer2.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	pong := make([]byte, 4)
	if _, err := io.ReadFull(peer2, pong); err != nil || string(pong) != "pong" {
		t.Fatalf("server-first pong = %q, %v", pong, err)
	}
	_ = peer2.Close()
	if err := <-done2; err != nil {
		t.Fatalf("server-first Serve error: %v", err)
	}
}

func TestServeDirectDomainUsesConfiguredUpstreamOnly(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 60))
	addr, _ := startTCPServer(t, func(c net.Conn) {
		defer c.Close()
		buf := make([]byte, 64)
		n, err := c.Read(buf)
		if err != nil {
			return
		}
		_, _ = c.Write(append([]byte("direct:"), buf[:n]...))
	})
	_, port, _ := net.SplitHostPort(addr)
	rules := `{"domain":"direct.invalid","outbound":"direct"}`
	e := mustNew(t, basicConfig(mock.addr, 60, rules))

	local, peer := socketPair(t, syscall.SOCK_STREAM)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "tcp", net.JoinHostPort("direct.invalid", port), local) }()
	_ = peer.SetDeadline(time.Now().Add(3 * time.Second))
	if _, err := peer.Write([]byte("hi")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 7)
	if _, err := io.ReadFull(peer, buf); err != nil {
		t.Fatalf("direct read: %v", err)
	}
	if string(buf) != "direct:"[:7] {
		t.Fatalf("direct reply %q", buf)
	}
	_ = peer.Close()
	if err := <-done; err != nil {
		t.Fatalf("direct Serve error: %v", err)
	}
	if mock.queries.Load() == 0 {
		t.Fatal("direct domain did not query configured upstream")
	}
}

func TestServeDirectFailureIsFailClosedNoSystemDNS(t *testing.T) {
	mock := startDNSMock(t, func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		return dnsmessage.Message{Header: dnsmessage.Header{RCode: dnsmessage.RCodeNameError}}
	})
	accepted := make(chan struct{}, 1)
	addr, _ := startTCPServer(t, func(c net.Conn) {
		accepted <- struct{}{}
		_ = c.Close()
	})
	_, port, _ := net.SplitHostPort(addr)
	rules := `{"domain":"localhost","outbound":"direct"}`
	e := mustNew(t, basicConfig(mock.addr, 60, rules))

	local, peer := net.Pipe()
	defer peer.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	err := e.Serve(ctx, "tcp", net.JoinHostPort("localhost", port), local)
	if err == nil {
		t.Fatal("direct resolution failure should fail")
	}
	select {
	case <-accepted:
		t.Fatal("direct path fell back to system DNS/localhost")
	case <-time.After(100 * time.Millisecond):
	}
}

func TestServeDirectIPCIDRAndReject(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 60))
	addr, _ := startTCPServer(t, func(c net.Conn) {
		defer c.Close()
		buf := make([]byte, 16)
		n, err := c.Read(buf)
		if err == nil {
			_, _ = c.Write(buf[:n])
		}
	})
	ip, port, _ := net.SplitHostPort(addr)
	rules := `{"cidr":"127.0.0.0/8","outbound":"direct"},{"domain":"deny.example","outbound":"reject"}`
	e := mustNew(t, basicConfig(mock.addr, 60, rules))

	local, peer := socketPair(t, syscall.SOCK_STREAM)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "tcp", net.JoinHostPort(ip, port), local) }()
	_ = peer.SetDeadline(time.Now().Add(2 * time.Second))
	_, _ = peer.Write([]byte("ok"))
	buf := make([]byte, 2)
	if _, err := io.ReadFull(peer, buf); err != nil {
		t.Fatalf("direct IP read: %v", err)
	}
	_ = peer.Close()
	if err := <-done; err != nil {
		t.Fatalf("direct IP Serve error: %v", err)
	}
	if mock.queries.Load() != 0 {
		t.Fatal("plain IP direct unexpectedly queried DNS")
	}

	// Reject fails before dialing either path.
	dl := &captureDialer{}
	e2 := mustNewWithDialer(t, basicConfig(mock.addr, 60, `{"domain":"deny.example","outbound":"reject"}`), dl.dial)
	l2, p2 := net.Pipe()
	err := e2.Serve(context.Background(), "tcp", "deny.example:443", l2)
	_ = p2.Close()
	if !errors.Is(err, errRejected) {
		t.Fatalf("reject got %v", err)
	}
	if len(dl.callsCopy()) != 0 || mock.queries.Load() != 0 {
		t.Fatal("reject caused dial or upstream DNS")
	}
}

func TestServeMultipleOutbounds(t *testing.T) {
	var dl captureDialer
	outbounds := testOutbound("primary") + "," + testOutbound("secondary")
	rules := `{"domain":"a.example","outbound":"primary"},{"domain":"b.example","outbound":"secondary"}`
	e := mustNewWithDialer(t, testConfigJSON(1500, "192.0.2.53:53", 60, outbounds, rules, "primary"), dl.dial)
	for _, tc := range []struct{ target, want string }{
		{"a.example:443", "primary"},
		{"b.example:8443", "secondary"},
		{"c.example:80", "primary"},
	} {
		local, peer := net.Pipe()
		err := e.Serve(context.Background(), "tcp", tc.target, local)
		_ = peer.Close()
		if err == nil {
			t.Fatalf("expected dial error for %s", tc.target)
		}
		calls := dl.callsCopy()
		last := calls[len(calls)-1]
		if last.outbound != tc.want || last.target != tc.target {
			t.Fatalf("target %s routed to %+v, want %s", tc.target, last, tc.want)
		}
	}
}

func TestServeUDPProxyDataServerFirstAndIdleTimeout(t *testing.T) {
	oldTimeout := udpIdleTimeout
	udpIdleTimeout = 150 * time.Millisecond
	defer func() { udpIdleTimeout = oldTimeout }()

	remoteServe, remotePeer := socketPair(t, syscall.SOCK_DGRAM)
	defer remotePeer.Close()
	var dl captureDialer
	dl.connFn = func(cfg, network, target string) (net.Conn, error) {
		if network != "udp" || cfg != "primary" || target != "udp.example:5000" {
			t.Errorf("unexpected UDP dial: %s %s %s", cfg, network, target)
		}
		return remoteServe, nil
	}
	e := mustNewWithDialer(t, basicConfig("192.0.2.53:53", 60, ""), dl.dial)
	local, peer := socketPair(t, syscall.SOCK_DGRAM)
	defer peer.Close()
	done := make(chan error, 1)
	go func() { done <- e.Serve(context.Background(), "udp", "udp.example:5000", local) }()

	_ = peer.SetDeadline(time.Now().Add(2 * time.Second))
	// Server-first datagram.
	if _, err := remotePeer.Write([]byte("banner")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 128)
	n, err := peer.Read(buf)
	if err != nil || string(buf[:n]) != "banner" {
		t.Fatalf("server-first UDP = %q, %v", buf[:n], err)
	}
	// Client-first datagram and reply.
	if _, err := peer.Write([]byte("hello")); err != nil {
		t.Fatal(err)
	}
	_ = remotePeer.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, err = remotePeer.Read(buf)
	if err != nil || string(buf[:n]) != "hello" {
		t.Fatalf("remote UDP = %q, %v", buf[:n], err)
	}
	if _, err := remotePeer.Write([]byte("world")); err != nil {
		t.Fatal(err)
	}
	_ = peer.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, err = peer.Read(buf)
	if err != nil || string(buf[:n]) != "world" {
		t.Fatalf("local UDP = %q, %v", buf[:n], err)
	}
	// Idle timeout closes the flow cleanly.
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("UDP idle Serve error: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("UDP Serve did not hit idle timeout")
	}
}

func TestServeUDPDirectDomain(t *testing.T) {
	oldTimeout := udpIdleTimeout
	udpIdleTimeout = 2 * time.Second
	defer func() { udpIdleTimeout = oldTimeout }()

	udpServer, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer udpServer.Close()
	go func() {
		buf := make([]byte, 65535)
		for {
			n, peer, err := udpServer.ReadFromUDP(buf)
			if err != nil {
				return
			}
			_, _ = udpServer.WriteToUDP(append([]byte("echo:"), buf[:n]...), peer)
		}
	}()
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 60))
	udpAddr := udpServer.LocalAddr().String()
	_, port, _ := net.SplitHostPort(udpAddr)
	rules := `{"domain":"direct.invalid","outbound":"direct"}`
	e := mustNew(t, basicConfig(mock.addr, 60, rules))

	local, peer := socketPair(t, syscall.SOCK_DGRAM)
	defer peer.Close()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "udp", net.JoinHostPort("direct.invalid", port), local) }()
	_ = peer.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := peer.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 128)
	n, err := peer.Read(buf)
	if err != nil || string(buf[:n]) != "echo:ping" {
		t.Fatalf("direct UDP reply = %q, %v", buf[:n], err)
	}
	cancel()
	if err := <-done; err != nil && !errors.Is(err, context.Canceled) {
		t.Fatalf("direct UDP Serve error: %v", err)
	}
	if mock.queries.Load() == 0 {
		t.Fatal("direct UDP did not use configured upstream")
	}
}

func TestServeCancelAndCloseCleanup(t *testing.T) {
	var dl captureDialer
	remoteServe, remotePeer := socketPair(t, syscall.SOCK_STREAM)
	defer remotePeer.Close()
	started := make(chan struct{}, 1)
	dl.connFn = func(cfg, network, target string) (net.Conn, error) {
		started <- struct{}{}
		return remoteServe, nil
	}
	e := mustNewWithDialer(t, basicConfig("192.0.2.53:53", 60, ""), dl.dial)
	local, peer := socketPair(t, syscall.SOCK_STREAM)
	defer peer.Close()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "tcp", "cancel.example:80", local) }()
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("dial did not start")
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("cancel error = %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Serve did not cancel")
	}

	// Engine.Close cancels and closes active connections, and rejects new work.
	remoteServe2, remotePeer2 := socketPair(t, syscall.SOCK_STREAM)
	defer remotePeer2.Close()
	started2 := make(chan struct{}, 1)
	dl2 := &captureDialer{connFn: func(cfg, network, target string) (net.Conn, error) {
		started2 <- struct{}{}
		return remoteServe2, nil
	}}
	e2 := mustNewWithDialer(t, basicConfig("192.0.2.53:53", 60, ""), dl2.dial)
	local2, peer2 := socketPair(t, syscall.SOCK_STREAM)
	defer peer2.Close()
	done2 := make(chan error, 1)
	go func() { done2 <- e2.Serve(context.Background(), "tcp", "close.example:80", local2) }()
	select {
	case <-started2:
	case <-time.After(2 * time.Second):
		t.Fatal("second dial did not start")
	}
	e2.Close()
	select {
	case err := <-done2:
		if err == nil {
			t.Fatal("Serve after Close should return error")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Serve not unblocked by Close")
	}
	if err := e2.Serve(context.Background(), "tcp", "x.example:80", socketOrNil(t)); !errors.Is(err, errClosed) {
		t.Fatalf("Serve after Close = %v, want errClosed", err)
	}
	e2.Close() // idempotent
}

func socketOrNil(t *testing.T) net.Conn {
	t.Helper()
	a, b := net.Pipe()
	_ = b.Close()
	return a
}

func TestServeInvalidInputs(t *testing.T) {
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, ""))
	if err := e.Serve(context.Background(), "tcp", "bad", socketOrNil(t)); err == nil {
		t.Fatal("expected invalid target error")
	}
	if err := e.Serve(context.Background(), "icmp", "127.0.0.1:80", socketOrNil(t)); err == nil {
		t.Fatal("expected invalid network error")
	}
	if err := e.Serve(context.Background(), "tcp", "", socketOrNil(t)); err == nil {
		t.Fatal("expected empty target error")
	}
	if err := e.Serve(context.Background(), "tcp", "host:99999", socketOrNil(t)); err == nil {
		t.Fatal("expected bad port error")
	}
	// Invalid target port format must not be accepted.
	if _, ok := parsePort("+80"); ok {
		t.Fatal("parsePort accepted plus")
	}
	if _, ok := parsePort("0"); ok {
		t.Fatal("parsePort accepted zero")
	}
}

func TestPortHelper(t *testing.T) {
	for _, s := range []string{"1", "53", "443", "65535"} {
		n, ok := parsePort(s)
		if !ok || strconv.Itoa(n) != s {
			t.Fatalf("parsePort(%q) = %d, %v", s, n, ok)
		}
	}
	for _, s := range []string{"", "0", "65536", "-1", "12x", "999999"} {
		if _, ok := parsePort(s); ok {
			t.Fatalf("parsePort(%q) succeeded", s)
		}
	}
}
