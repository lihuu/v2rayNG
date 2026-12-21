package bridge

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

type fakeEngine struct {
	plan     string
	serve    func(context.Context, string, string, net.Conn) error
	closed   atomic.Int32
	serveCnt atomic.Int32
}

func (e *fakeEngine) NativePlan() string {
	if e.plan != "" {
		return e.plan
	}
	return "direct-v1 1500 reject\n"
}

func (e *fakeEngine) Serve(ctx context.Context, network, target string, local net.Conn) error {
	e.serveCnt.Add(1)
	if e.serve != nil {
		return e.serve(ctx, network, target, local)
	}
	return nil
}

func (e *fakeEngine) Close() {
	e.closed.Add(1)
}

func makeSocketPair(t *testing.T, typ int) [2]int {
	t.Helper()
	fds, err := syscall.Socketpair(syscall.AF_UNIX, typ, 0)
	if err != nil {
		t.Fatalf("Socketpair: %v", err)
	}
	return fds
}

func makeControl(t *testing.T) (cEnd, goEnd int) {
	t.Helper()
	pair := makeSocketPair(t, syscall.SOCK_DGRAM)
	f := &testFD{fd: pair[0]}
	t.Cleanup(f.Close)
	return pair[0], pair[1]
}

type testFD struct {
	fd     int
	closed bool
}

func (f *testFD) Close() {
	if !f.closed {
		_ = syscall.Close(f.fd)
		f.closed = true
	}
}

func wrapConn(t *testing.T, fd int) *net.UnixConn {
	t.Helper()
	f := os.NewFile(uintptr(fd), "dce-test-peer")
	if f == nil {
		_ = syscall.Close(fd)
		t.Fatal("NewFile returned nil")
	}
	conn, err := net.FileConn(f)
	_ = f.Close()
	if err != nil {
		t.Fatalf("FileConn: %v", err)
	}
	uc, ok := conn.(*net.UnixConn)
	if !ok {
		_ = conn.Close()
		t.Fatalf("FileConn returned %T, want *net.UnixConn", conn)
	}
	t.Cleanup(func() { _ = uc.Close() })
	return uc
}

func sendMsg(t *testing.T, controlFD int, data []byte, fds ...int) {
	t.Helper()
	var oob []byte
	if len(fds) > 0 {
		oob = syscall.UnixRights(fds...)
	}
	if err := syscall.Sendmsg(controlFD, data, oob, nil, 0); err != nil {
		t.Fatalf("Sendmsg: %v", err)
	}
}

// sendTargetPair leaves the sender's copy of the Go-end fd open until the
// caller closes it. On Darwin, closing the only sender reference before the
// receiver has consumed SCM_RIGHTS can make a later write lose data. Callers
// close sender after the injected engine observed Serve starting.
func sendTargetPair(t *testing.T, controlFD int, header []byte, sockType int) (*net.UnixConn, *testFD) {
	t.Helper()
	pair := makeSocketPair(t, sockType)
	sendMsg(t, controlFD, header, pair[1])
	sender := &testFD{fd: pair[1]}
	t.Cleanup(sender.Close)
	return wrapConn(t, pair[0]), sender
}

// sendTarget closes the sender fd immediately. Used for malformed/rejected
// targets where the engine must never see the descriptor.
func sendTarget(t *testing.T, controlFD int, header []byte, sockType int) *net.UnixConn {
	t.Helper()
	pair := makeSocketPair(t, sockType)
	sendMsg(t, controlFD, header, pair[1])
	_ = syscall.Close(pair[1])
	return wrapConn(t, pair[0])
}

func makeHeader(proto byte, ip net.IP, port uint16) []byte {
	msg := make([]byte, ControlMessageSize)
	msg[0] = proto
	if v4 := ip.To4(); v4 != nil {
		msg[1] = 4
		copy(msg[4:8], v4)
	} else {
		msg[1] = 6
		copy(msg[4:20], ip.To16())
	}
	binary.BigEndian.PutUint16(msg[2:4], port)
	return msg
}

func expectClosed(t *testing.T, c *net.UnixConn) {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 1)
	_, err := c.Read(buf)
	if err == nil {
		t.Fatal("expected peer to be closed, read succeeded")
	}
	if ne, ok := err.(net.Error); ok && ne.Timeout() {
		t.Fatalf("peer was not closed before deadline: %v", err)
	}
}

func assertFDClosed(t *testing.T, fd int) {
	t.Helper()
	if _, err := syscall.GetsockoptInt(fd, syscall.SOL_SOCKET, syscall.SO_TYPE); err == nil {
		t.Fatalf("fd %d is still open", fd)
	}
}

func waitCondition(t *testing.T, timeout time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("condition not met before timeout")
}

func activeCount(b *Bridge) int {
	b.mu.Lock()
	s := b.active
	b.mu.Unlock()
	if s == nil {
		return 0
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.active)
}

func openFDCount(t *testing.T) int {
	t.Helper()
	dir := "/proc/self/fd"
	if _, err := os.Stat(dir); err != nil {
		dir = "/dev/fd"
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatalf("ReadDir(%s): %v", dir, err)
	}
	return len(entries)
}

func waitOpenFDCount(t *testing.T, limit int) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if openFDCount(t) <= limit {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("open fd count leaked: limit %d, now %d", limit, openFDCount(t))
}

func TestStartPlanDuplicateStopRestart(t *testing.T) {
	var mu sync.Mutex
	var configs []string
	engines := make([]*fakeEngine, 0, 2)
	b := New(func(config string) (RouteEngine, error) {
		mu.Lock()
		defer mu.Unlock()
		configs = append(configs, config)
		e := &fakeEngine{plan: "direct-v1 1400 reject\nany 198.18.0.0/15 reject\n"}
		engines = append(engines, e)
		return e, nil
	}, Options{})

	ctrl, goEnd := makeControl(t)
	plan, err := b.Start(goEnd, `{"version":2}`, 65536)
	if err != nil {
		t.Fatalf("Start: %v", err)
	}
	assertFDClosed(t, goEnd)
	wantPlan := "direct-v1 1400 reject\nany 198.18.0.0/15 reject\n"
	if plan != wantPlan {
		t.Fatalf("plan = %q, want %q", plan, wantPlan)
	}
	if !b.Running() {
		t.Fatal("bridge should be running")
	}

	// Duplicate start must be rejected and must still close the new fd.
	ctrl2, goEnd2 := makeControl(t)
	if _, err := b.Start(goEnd2, `{"version":2}`, 65536); !errors.Is(err, ErrAlreadyRunning) {
		t.Fatalf("duplicate Start error = %v, want ErrAlreadyRunning", err)
	}
	assertFDClosed(t, goEnd2)

	b.Stop()
	if b.Running() {
		t.Fatal("bridge should be stopped")
	}
	if len(engines) != 1 || engines[0].closed.Load() != 1 {
		t.Fatalf("engine close count = %d", engines[0].closed.Load())
	}
	b.Stop() // idempotent
	if engines[0].closed.Load() != 1 {
		t.Fatal("second Stop closed engine again")
	}

	// Restart with a fresh control socket.
	ctrl3, goEnd3 := makeControl(t)
	if _, err := b.Start(goEnd3, `{"version":2,"restart":true}`, 65536); err != nil {
		t.Fatalf("restart Start: %v", err)
	}
	assertFDClosed(t, goEnd3)
	if len(configs) != 2 || configs[0] != `{"version":2}` || configs[1] != `{"version":2,"restart":true}` {
		t.Fatalf("factory configs = %#v", configs)
	}
	b.Stop()
	_ = ctrl
	_ = ctrl2
	_ = ctrl3
}

func TestStartFailureAlwaysClosesControlFD(t *testing.T) {
	t.Run("factory error", func(t *testing.T) {
		b := New(func(string) (RouteEngine, error) {
			return nil, errors.New("bad config")
		}, Options{})
		_, goEnd := makeControl(t)
		if _, err := b.Start(goEnd, "bad", 65536); err == nil {
			t.Fatal("expected error")
		}
		assertFDClosed(t, goEnd)
		if b.Running() {
			t.Fatal("bridge should not be running")
		}
	})

	t.Run("plan capacity", func(t *testing.T) {
		eng := &fakeEngine{plan: "direct-v1 1500 reject\n"}
		b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{})
		_, goEnd := makeControl(t)
		if _, err := b.Start(goEnd, "cfg", 8); !errors.Is(err, ErrInvalidPlanCapacity) {
			t.Fatalf("Start error = %v", err)
		}
		assertFDClosed(t, goEnd)
		if eng.closed.Load() != 1 {
			t.Fatalf("engine close count = %d", eng.closed.Load())
		}
	})

	t.Run("zero capacity", func(t *testing.T) {
		called := false
		b := New(func(string) (RouteEngine, error) {
			called = true
			return &fakeEngine{}, nil
		}, Options{})
		_, goEnd := makeControl(t)
		if _, err := b.Start(goEnd, "cfg", 0); err == nil {
			t.Fatal("expected error")
		}
		assertFDClosed(t, goEnd)
		if called {
			t.Fatal("factory should not run")
		}
	})

	t.Run("stream control socket", func(t *testing.T) {
		b := New(func(string) (RouteEngine, error) { return &fakeEngine{}, nil }, Options{})
		pair := makeSocketPair(t, syscall.SOCK_STREAM)
		f := &testFD{fd: pair[0]}
		t.Cleanup(f.Close)
		if _, err := b.Start(pair[1], "cfg", 65536); !errors.Is(err, ErrInvalidControlSocket) {
			t.Fatalf("Start error = %v", err)
		}
		assertFDClosed(t, pair[1])
	})

	t.Run("negative fd", func(t *testing.T) {
		b := New(func(string) (RouteEngine, error) { return &fakeEngine{}, nil }, Options{})
		if _, err := b.Start(-1, "cfg", 65536); err == nil {
			t.Fatal("expected error")
		}
	})
}

func TestTCPTargetAndHalfClose(t *testing.T) {
	started := make(chan struct{})
	writeDone := make(chan struct{})
	release := make(chan struct{})
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		close(started)
		if network != "tcp" || target != "1.2.3.4:8080" {
			return fmt.Errorf("unexpected target %s %s", network, target)
		}
		cw, ok := local.(interface{ CloseWrite() error })
		if !ok {
			return errors.New("TCP local does not support CloseWrite")
		}
		data, err := io.ReadAll(local)
		if err != nil {
			return err
		}
		if string(data) != "ping" {
			return fmt.Errorf("got %q", data)
		}
		if _, err := local.Write([]byte("pong")); err != nil {
			return err
		}
		if err := cw.CloseWrite(); err != nil {
			return err
		}
		close(writeDone)
		<-release
		return nil
	}

	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}

	peer, sender := sendTargetPair(t, ctrl, makeHeader(6, net.ParseIP("1.2.3.4"), 8080), syscall.SOCK_STREAM)
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("Serve not started")
	}
	sender.Close()
	_ = peer.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := peer.Write([]byte("ping")); err != nil {
		t.Fatalf("write ping: %v", err)
	}
	if err := peer.CloseWrite(); err != nil {
		t.Fatalf("peer CloseWrite: %v", err)
	}

	select {
	case <-writeDone:
	case <-time.After(2 * time.Second):
		t.Fatal("server did not finish writing and half-closing")
	}
	// The fake engine is still blocked in Serve; EOF here proves the Go side
	// supports TCP CloseWrite rather than only closing when Serve returns.
	got, err := io.ReadAll(peer)
	if err != nil {
		t.Fatalf("read pong: %v", err)
	}
	if !bytes.Equal(got, []byte("pong")) {
		t.Fatalf("pong = %q", got)
	}
	close(release)
	waitCondition(t, 2*time.Second, func() bool { return activeCount(b) == 0 })
	b.Stop()
	if eng.closed.Load() != 1 {
		t.Fatalf("engine close count = %d", eng.closed.Load())
	}
}

func TestIPv6TargetFormatting(t *testing.T) {
	targets := make(chan string, 1)
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		targets <- network + "|" + target
		return nil
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}
	peer, sender := sendTargetPair(t, ctrl, makeHeader(6, net.ParseIP("2001:db8::1"), 8443), syscall.SOCK_STREAM)
	select {
	case got := <-targets:
		if got != "tcp|[2001:db8::1]:8443" {
			t.Fatalf("target = %q", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Serve not called")
	}
	sender.Close()
	expectClosed(t, peer)
	b.Stop()
}

func TestMalformedControlMessagesRejectedAndFDsClosed(t *testing.T) {
	calls := make(chan string, 16)
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		calls <- network + "|" + target
		return nil
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}

	validTCP := makeHeader(6, net.ParseIP("203.0.113.7"), 443)
	validUDP := makeHeader(17, net.ParseIP("192.0.2.53"), 53)

	cases := []struct {
		name string
		hdr  []byte
		typ  int
	}{
		{"short header", validTCP[:19], syscall.SOCK_STREAM},
		{"long header", append(append([]byte{}, validTCP...), 0), syscall.SOCK_STREAM},
		{"bad proto", func() []byte { h := append([]byte{}, validTCP...); h[0] = 7; return h }(), syscall.SOCK_STREAM},
		{"bad family", func() []byte { h := append([]byte{}, validTCP...); h[1] = 5; return h }(), syscall.SOCK_STREAM},
		{"port zero", func() []byte { h := append([]byte{}, validTCP...); h[2], h[3] = 0, 0; return h }(), syscall.SOCK_STREAM},
		{"ipv4 padding", func() []byte { h := append([]byte{}, validTCP...); h[10] = 1; return h }(), syscall.SOCK_STREAM},
		{"unspecified ipv4", makeHeader(6, net.IPv4zero, 80), syscall.SOCK_STREAM},
		{"unspecified ipv6", makeHeader(6, net.IPv6zero, 80), syscall.SOCK_STREAM},
		{"udp with stream fd", validUDP, syscall.SOCK_STREAM},
		{"tcp with dgram fd", validTCP, syscall.SOCK_DGRAM},
	}
	for _, tc := range cases {
		baseline := openFDCount(t)
		peer := sendTarget(t, ctrl, tc.hdr, tc.typ)
		if tc.typ == syscall.SOCK_STREAM {
			expectClosed(t, peer)
		}
		// The peer connection accounts for one open fd. Anything above that
		// means the rejected SCM_RIGHTS descriptor leaked.
		waitOpenFDCount(t, baseline+1)
	}

	// Message with no fd.
	sendMsg(t, ctrl, validTCP)
	// Message with two fds: both received fds must be closed and rejected.
	p1 := makeSocketPair(t, syscall.SOCK_STREAM)
	p2 := makeSocketPair(t, syscall.SOCK_STREAM)
	sendMsg(t, ctrl, validTCP, p1[1], p2[1])
	_ = syscall.Close(p1[1])
	_ = syscall.Close(p2[1])
	expectClosed(t, wrapConn(t, p1[0]))
	expectClosed(t, wrapConn(t, p2[0]))

	select {
	case got := <-calls:
		t.Fatalf("malformed message reached Serve: %s", got)
	case <-time.After(100 * time.Millisecond):
	}

	// A valid UDP target still works after all malformed messages.
	baseline := openFDCount(t)
	_, sender := sendTargetPair(t, ctrl, validUDP, syscall.SOCK_DGRAM)
	select {
	case got := <-calls:
		if got != "udp|192.0.2.53:53" {
			t.Fatalf("valid target = %q", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("valid target did not reach Serve")
	}
	sender.Close()
	waitOpenFDCount(t, baseline+1)
	b.Stop()
}

func TestUDPEchoPeerCloseDoesNotStopBridge(t *testing.T) {
	calls := make(chan string, 8)
	started := make(chan struct{}, 8)
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		calls <- network + "|" + target
		started <- struct{}{}
		buf := make([]byte, 128)
		for {
			n, err := local.Read(buf)
			if err != nil {
				return nil
			}
			if n == 0 {
				continue
			}
			reply := append([]byte("echo:"), buf[:n]...)
			if _, err := local.Write(reply); err != nil {
				return nil
			}
		}
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{UDPIdleTimeout: time.Second})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}

	peer1, sender1 := sendTargetPair(t, ctrl, makeHeader(17, net.ParseIP("192.0.2.53"), 53), syscall.SOCK_DGRAM)
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("Serve not started")
	}
	sender1.Close()
	_ = peer1.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := peer1.Write([]byte("ping")); err != nil {
		t.Fatalf("write udp: %v", err)
	}
	buf := make([]byte, 64)
	n, err := peer1.Read(buf)
	if err != nil || string(buf[:n]) != "echo:ping" {
		t.Fatalf("udp reply = %q, err=%v", buf[:n], err)
	}
	if got := <-calls; got != "udp|192.0.2.53:53" {
		t.Fatalf("target = %q", got)
	}
	// Simulate C closing this single UDP target.
	_ = peer1.Close()
	waitCondition(t, 2*time.Second, func() bool { return activeCount(b) == 0 })
	if !b.Running() {
		t.Fatal("closing one UDP target stopped the bridge")
	}

	// A new UDP target can still be served.
	peer2, sender2 := sendTargetPair(t, ctrl, makeHeader(17, net.ParseIP("198.51.100.53"), 53), syscall.SOCK_DGRAM)
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("second Serve not started")
	}
	sender2.Close()
	_ = peer2.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := peer2.Write([]byte("again")); err != nil {
		t.Fatalf("write udp2: %v", err)
	}
	n, err = peer2.Read(buf)
	if err != nil || string(buf[:n]) != "echo:again" {
		t.Fatalf("udp2 reply = %q, err=%v", buf[:n], err)
	}
	b.Stop()
}

func TestUDPIdleTimeoutRecyclesTarget(t *testing.T) {
	started := make(chan struct{}, 4)
	finished := make(chan error, 4)
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		started <- struct{}{}
		buf := make([]byte, 64)
		_, err := local.Read(buf)
		finished <- err
		return nil
	}
	const idle = 150 * time.Millisecond
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{
		MaxConnections: 1,
		UDPIdleTimeout: idle,
	})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}
	start := time.Now()
	_, sender := sendTargetPair(t, ctrl, makeHeader(17, net.ParseIP("192.0.2.53"), 53), syscall.SOCK_DGRAM)
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("Serve not started")
	}
	sender.Close()
	select {
	case err := <-finished:
		if err == nil {
			t.Fatal("idle read returned nil error")
		}
		if elapsed := time.Since(start); elapsed < idle/2 {
			t.Fatalf("idle recycled too early: %v", elapsed)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("idle UDP target was not recycled")
	}
	waitCondition(t, 2*time.Second, func() bool { return activeCount(b) == 0 })
	if !b.Running() {
		t.Fatal("bridge exited on UDP idle recycle")
	}
	// Capacity was freed: another target can be accepted.
	_, sender2 := sendTargetPair(t, ctrl, makeHeader(17, net.ParseIP("198.51.100.53"), 53), syscall.SOCK_DGRAM)
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("second target not started after recycle")
	}
	sender2.Close()
	select {
	case <-finished:
	case <-time.After(2 * time.Second):
		t.Fatal("second target not recycled")
	}
	b.Stop()
}

func TestMaxConnectionsRejectsExtraTarget(t *testing.T) {
	started := make(chan struct{}, 4)
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		started <- struct{}{}
		<-ctx.Done()
		return ctx.Err()
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{MaxConnections: 2})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}
	_, sender1 := sendTargetPair(t, ctrl, makeHeader(6, net.ParseIP("203.0.113.1"), 443), syscall.SOCK_STREAM)
	_, sender2 := sendTargetPair(t, ctrl, makeHeader(6, net.ParseIP("203.0.113.2"), 443), syscall.SOCK_STREAM)
	for i := 0; i < 2; i++ {
		select {
		case <-started:
		case <-time.After(2 * time.Second):
			t.Fatal("Serve not started")
		}
	}
	sender1.Close()
	sender2.Close()
	peer3 := sendTarget(t, ctrl, makeHeader(6, net.ParseIP("203.0.113.3"), 443), syscall.SOCK_STREAM)
	expectClosed(t, peer3)
	if got := eng.serveCnt.Load(); got != 2 {
		t.Fatalf("Serve count = %d, want 2", got)
	}
	b.Stop()
	if eng.closed.Load() != 1 {
		t.Fatalf("engine close count = %d", eng.closed.Load())
	}
}

func TestStopCancelsAndWaits(t *testing.T) {
	started := make(chan struct{}, 1)
	canceled := make(chan struct{}, 1)
	release := make(chan struct{})
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		started <- struct{}{}
		<-ctx.Done()
		canceled <- struct{}{}
		<-release
		return nil
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}
	_, sender := sendTargetPair(t, ctrl, makeHeader(6, net.ParseIP("192.0.2.1"), 443), syscall.SOCK_STREAM)
	select {
	case <-started:
	case <-time.After(2 * time.Second):
		t.Fatal("Serve not started")
	}
	sender.Close()
	stopDone := make(chan struct{})
	go func() {
		b.Stop()
		close(stopDone)
	}()
	select {
	case <-canceled:
	case <-time.After(2 * time.Second):
		t.Fatal("Serve context not canceled")
	}
	select {
	case <-stopDone:
		t.Fatal("Stop returned before Serve finished")
	case <-time.After(100 * time.Millisecond):
	}
	close(release)
	select {
	case <-stopDone:
	case <-time.After(2 * time.Second):
		t.Fatal("Stop did not return after Serve finished")
	}
	if b.Running() {
		t.Fatal("bridge still running")
	}
	if eng.closed.Load() != 1 {
		t.Fatalf("engine close count = %d", eng.closed.Load())
	}
}

func TestConcurrentTCPTargets(t *testing.T) {
	started := make(chan struct{}, 8)
	eng := &fakeEngine{}
	eng.serve = func(ctx context.Context, network, target string, local net.Conn) error {
		started <- struct{}{}
		data, err := io.ReadAll(local)
		if err != nil {
			return err
		}
		_, err = local.Write(append([]byte("ok:"), data...))
		return err
	}
	b := New(func(string) (RouteEngine, error) { return eng, nil }, Options{MaxConnections: 16})
	ctrl, goEnd := makeControl(t)
	if _, err := b.Start(goEnd, "cfg", 65536); err != nil {
		t.Fatalf("Start: %v", err)
	}

	const count = 8
	peers := make([]*net.UnixConn, count)
	senders := make([]*testFD, count)
	for i := 0; i < count; i++ {
		hdr := makeHeader(6, net.IPv4(203, 0, 113, byte(i+1)), uint16(1000+i))
		peers[i], senders[i] = sendTargetPair(t, ctrl, hdr, syscall.SOCK_STREAM)
	}
	for i := 0; i < count; i++ {
		select {
		case <-started:
		case <-time.After(2 * time.Second):
			t.Fatal("Serve not started for all targets")
		}
	}
	for i := 0; i < count; i++ {
		senders[i].Close()
	}

	var wg sync.WaitGroup
	errs := make(chan error, count)
	for i := 0; i < count; i++ {
		i := i
		wg.Add(1)
		go func() {
			defer wg.Done()
			peer := peers[i]
			_ = peer.SetDeadline(time.Now().Add(3 * time.Second))
			payload := fmt.Sprintf("msg-%d", i)
			if _, err := peer.Write([]byte(payload)); err != nil {
				errs <- err
				return
			}
			if err := peer.CloseWrite(); err != nil {
				errs <- err
				return
			}
			got, err := io.ReadAll(peer)
			if err != nil {
				errs <- err
				return
			}
			if string(got) != "ok:"+payload {
				errs <- fmt.Errorf("got %q", got)
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
	waitCondition(t, 2*time.Second, func() bool { return activeCount(b) == 0 })
	b.Stop()
}
