// Package bridge implements the Go side of the private direct-core control
// channel. The C side creates an AF_UNIX SOCK_DGRAM socketpair, passes the Go
// end once to Start, and thereafter sends one target fd per datagram using
// SCM_RIGHTS with a fixed 20-byte destination header.
package bridge

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	// ControlMessageSize is the fixed destination header length.
	ControlMessageSize = 20
	// DefaultMaxConnections bounds concurrently served targets.
	DefaultMaxConnections = 256

	maxRightsFDs = 64
)

var (
	ErrAlreadyRunning       = errors.New("direct core engine already running")
	ErrInvalidFD            = errors.New("invalid control fd")
	ErrInvalidPlanCapacity  = errors.New("native plan buffer too small")
	ErrInvalidControl       = errors.New("invalid control message")
	ErrInvalidControlSocket = errors.New("control fd is not an AF_UNIX datagram socket")
	ErrTooManyConnections   = errors.New("too many active targets")
	ErrNilEngine            = errors.New("route engine factory returned nil")
)

// RouteEngine is the subset of route.Engine needed by the bridge. Keeping the
// interface here lets the bridge be tested with an injected engine.
type RouteEngine interface {
	NativePlan() string
	Serve(ctx context.Context, network, target string, local net.Conn) error
	Close()
}

// Factory constructs a route engine from the strict direct-v2 JSON config.
type Factory func(config string) (RouteEngine, error)

// Options tunes resource limits. Zero values use the defaults.
type Options struct {
	MaxConnections int
	// Optional watchdog for engines without their own idle timeout.
	// Production route.Serve owns both DNS and UDP expiry.
	UDPIdleTimeout time.Duration
}

func (o Options) normalize() Options {
	if o.MaxConnections <= 0 {
		o.MaxConnections = DefaultMaxConnections
	}
	return o
}

// Bridge owns the single active control session.
type Bridge struct {
	opMu    sync.Mutex
	mu      sync.Mutex
	active  *session
	factory Factory
	opts    Options

	diagEnabled atomic.Bool
	serveTotal  atomic.Uint64
	serveErrors atomic.Uint64
	servePanics atomic.Uint64
}

// New creates a bridge with a route engine factory.
func New(factory Factory, opts Options) *Bridge {
	return &Bridge{
		factory: factory,
		opts:    opts.normalize(),
	}
}

// CloseFD closes an fd that was handed to Go from C. It is used when exported
// start validation fails before a control connection is built.
func CloseFD(fd int) {
	if fd >= 0 {
		_ = syscall.Close(fd)
	}
}

// Start validates config, creates the engine, writes the native plan contract
// to the returned string, and starts serving the control channel. The supplied
// fd (the original Go end of the control socketpair) is always closed before
// Start returns, on success or failure.
func (b *Bridge) Start(fd int, config string, capacity int) (string, error) {
	b.opMu.Lock()
	defer b.opMu.Unlock()

	if fd < 0 {
		return "", ErrInvalidFD
	}
	if err := validateControlFD(fd); err != nil {
		CloseFD(fd)
		return "", err
	}
	if capacity < 1 {
		CloseFD(fd)
		return "", ErrInvalidPlanCapacity
	}

	// Take a net-owned duplicate, then close the original C-passed fd.
	f := os.NewFile(uintptr(fd), "dce-control")
	if f == nil {
		CloseFD(fd)
		return "", ErrInvalidFD
	}
	conn, err := net.FileConn(f)
	_ = f.Close()
	if err != nil {
		return "", fmt.Errorf("control socket: %w", err)
	}
	uc, ok := conn.(*net.UnixConn)
	if !ok {
		_ = conn.Close()
		return "", ErrInvalidControlSocket
	}

	b.mu.Lock()
	if b.active != nil {
		b.mu.Unlock()
		_ = uc.Close()
		return "", ErrAlreadyRunning
	}
	if b.factory == nil {
		b.mu.Unlock()
		_ = uc.Close()
		return "", ErrNilEngine
	}
	engine, err := b.factory(config)
	if err != nil {
		b.mu.Unlock()
		_ = uc.Close()
		return "", err
	}
	if engine == nil {
		b.mu.Unlock()
		_ = uc.Close()
		return "", ErrNilEngine
	}
	plan := engine.NativePlan()
	if strings.IndexByte(plan, 0) >= 0 || len(plan)+1 > capacity {
		engine.Close()
		b.mu.Unlock()
		_ = uc.Close()
		return "", ErrInvalidPlanCapacity
	}

	ctx, cancel := context.WithCancel(context.Background())
	s := &session{
		bridge:  b,
		engine:  engine,
		control: uc,
		ctx:     ctx,
		cancel:  cancel,
		opts:    b.opts,
		active:  make(map[net.Conn]struct{}),
		done:    make(chan struct{}),
	}
	s.wg.Add(1)
	b.active = s
	b.mu.Unlock()

	go s.run()
	go s.monitor()
	return plan, nil
}

// Stop cancels and closes the active session and waits for all bridge
// goroutines and engine cleanup to finish. It is safe to call repeatedly.
func (b *Bridge) Stop() {
	b.opMu.Lock()
	defer b.opMu.Unlock()

	b.mu.Lock()
	s := b.active
	b.mu.Unlock()
	if s == nil {
		return
	}
	s.shutdown()
	<-s.done
}

// ActiveEngine returns the current engine for an explicitly synchronized
// handover. The caller may capture only state whose owner is safe after Close.
func (b *Bridge) ActiveEngine() RouteEngine {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.active == nil {
		return nil
	}
	return b.active.engine
}

// Running reports whether a session is currently active.
func (b *Bridge) Running() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.active != nil
}

func validateControlFD(fd int) error {
	typ, err := syscall.GetsockoptInt(fd, syscall.SOL_SOCKET, syscall.SO_TYPE)
	if err != nil || typ != syscall.SOCK_DGRAM {
		return ErrInvalidControlSocket
	}
	sa, err := syscall.Getsockname(fd)
	if err != nil {
		return ErrInvalidControlSocket
	}
	if _, ok := sa.(*syscall.SockaddrUnix); !ok {
		return ErrInvalidControlSocket
	}
	return nil
}

type session struct {
	bridge  *Bridge
	engine  RouteEngine
	control *net.UnixConn
	ctx     context.Context
	cancel  context.CancelFunc
	opts    Options

	mu       sync.Mutex
	stopping bool
	active   map[net.Conn]struct{}

	wg       sync.WaitGroup
	stopOnce sync.Once
	done     chan struct{}
}

func (s *session) run() {
	defer s.wg.Done()
	defer s.shutdown()

	data := make([]byte, 64)
	oob := make([]byte, syscall.CmsgSpace(4*maxRightsFDs))

	for {
		n, oobn, flags, _, err := s.control.ReadMsgUnix(data, oob)
		if err != nil {
			if oobn > 0 && oobn <= len(oob) {
				closeAllFDs(extractFDs(oob[:oobn]))
			}
			return
		}
		if n == 0 && oobn == 0 {
			// Peer closed the control socket (or sent an empty message).
			return
		}

		fds, ferr := extractFDsWithError(oob[:oobn])
		if ferr != nil {
			closeAllFDs(fds)
			continue
		}
		if flags&(syscall.MSG_CTRUNC|syscall.MSG_TRUNC) != 0 {
			closeAllFDs(fds)
			continue
		}
		if len(fds) != 1 {
			closeAllFDs(fds)
			continue
		}
		rawFD := fds[0]
		if n != ControlMessageSize {
			_ = syscall.Close(rawFD)
			continue
		}
		proto, network, target, perr := parseTarget(data[:n])
		if perr != nil {
			_ = syscall.Close(rawFD)
			continue
		}

		expectedType := syscall.SOCK_STREAM
		if proto == 17 {
			expectedType = syscall.SOCK_DGRAM
		}
		typ, gerr := syscall.GetsockoptInt(rawFD, syscall.SOL_SOCKET, syscall.SO_TYPE)
		if gerr != nil || typ != expectedType {
			_ = syscall.Close(rawFD)
			continue
		}

		conn, cerr := fdToConn(rawFD)
		if cerr != nil {
			continue
		}
		if !s.addConn(conn) {
			_ = conn.Close()
			continue
		}
		go s.serve(conn, network, target)
	}
}

func (s *session) monitor() {
	s.wg.Wait()
	s.bridge.mu.Lock()
	if s.bridge.active == s {
		s.bridge.active = nil
	}
	s.bridge.mu.Unlock()
	close(s.done)
}

func (s *session) shutdown() {
	s.stopOnce.Do(func() {
		s.mu.Lock()
		s.stopping = true
		conns := make([]net.Conn, 0, len(s.active))
		for c := range s.active {
			conns = append(conns, c)
		}
		s.mu.Unlock()

		s.cancel()
		_ = s.control.Close()
		for _, c := range conns {
			_ = c.Close()
		}
		s.engine.Close()
	})
}

func (s *session) addConn(c net.Conn) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.stopping || len(s.active) >= s.opts.MaxConnections {
		return false
	}
	s.active[c] = struct{}{}
	s.wg.Add(1)
	return true
}

func (s *session) serve(conn net.Conn, network, target string) {
	defer s.wg.Done()
	defer func() {
		// An engine panic must not abort the shared library process.
		if recover() != nil && s.bridge.diagEnabled.Load() {
			s.bridge.servePanics.Add(1)
		}
		s.mu.Lock()
		delete(s.active, conn)
		s.mu.Unlock()
		_ = conn.Close()
	}()

	serveCtx, cancel := context.WithCancel(s.ctx)
	var watcherDone chan struct{}
	serveConn := conn

	if network == "udp" && s.opts.UDPIdleTimeout > 0 {
		tracked := &activityConn{Conn: conn}
		tracked.last.Store(time.Now().UnixNano())
		serveConn = tracked
		watcherDone = make(chan struct{})
		timeout := s.opts.UDPIdleTimeout
		go func() {
			defer close(watcherDone)
			timer := time.NewTimer(timeout)
			defer timer.Stop()
			for {
				select {
				case <-serveCtx.Done():
					return
				case <-timer.C:
					last := time.Unix(0, tracked.last.Load())
					if remaining := timeout - time.Since(last); remaining > 0 {
						timer.Reset(remaining)
					} else {
						cancel()
						_ = conn.Close()
						return
					}
				}
			}
		}()
	}

	defer func() {
		cancel()
		if watcherDone != nil {
			<-watcherDone
		}
	}()

	// For TCP, conn is the raw *net.UnixConn so CloseWrite/CloseRead remain
	// available to the route engine for TCP half-close handling.
	if s.bridge.diagEnabled.Load() {
		s.bridge.serveTotal.Add(1)
	}
	if err := s.engine.Serve(serveCtx, network, target, serveConn); err != nil {
		if s.bridge.diagEnabled.Load() {
			s.bridge.serveErrors.Add(1)
		}
	}
}

type activityConn struct {
	net.Conn
	last atomic.Int64
}

func (c *activityConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		c.last.Store(time.Now().UnixNano())
	}
	return n, err
}

func (c *activityConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	if n > 0 {
		c.last.Store(time.Now().UnixNano())
	}
	return n, err
}

func (c *activityConn) CloseRead() error {
	if cr, ok := c.Conn.(interface{ CloseRead() error }); ok {
		return cr.CloseRead()
	}
	return nil
}

func (c *activityConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func parseTarget(msg []byte) (byte, string, string, error) {
	if len(msg) != ControlMessageSize {
		return 0, "", "", ErrInvalidControl
	}
	proto := msg[0]
	if proto != 6 && proto != 17 {
		return 0, "", "", ErrInvalidControl
	}
	family := msg[1]
	port := binary.BigEndian.Uint16(msg[2:4])
	if port == 0 {
		return 0, "", "", ErrInvalidControl
	}

	var ip net.IP
	switch family {
	case 4:
		for _, v := range msg[8:20] {
			if v != 0 {
				return 0, "", "", ErrInvalidControl
			}
		}
		ip = net.IPv4(msg[4], msg[5], msg[6], msg[7])
	case 6:
		raw := make(net.IP, net.IPv6len)
		copy(raw, msg[4:20])
		ip = raw
	default:
		return 0, "", "", ErrInvalidControl
	}
	if ip.IsUnspecified() {
		return 0, "", "", ErrInvalidControl
	}
	network := "tcp"
	if proto == 17 {
		network = "udp"
	}
	target := net.JoinHostPort(ip.String(), strconv.Itoa(int(port)))
	return proto, network, target, nil
}

func extractFDs(oob []byte) []int {
	fds, _ := extractFDsWithError(oob)
	return fds
}

func extractFDsWithError(oob []byte) ([]int, error) {
	if len(oob) == 0 {
		return nil, nil
	}
	msgs, err := syscall.ParseSocketControlMessage(oob)
	if err != nil {
		return nil, err
	}
	var fds []int
	for i := range msgs {
		m := &msgs[i]
		if m.Header.Level != syscall.SOL_SOCKET || m.Header.Type != syscall.SCM_RIGHTS {
			return fds, ErrInvalidControl
		}
		if len(m.Data) == 0 || len(m.Data)%4 != 0 {
			return fds, ErrInvalidControl
		}
		rights, err := syscall.ParseUnixRights(m)
		if err != nil {
			return fds, err
		}
		fds = append(fds, rights...)
	}
	return fds, nil
}

func closeAllFDs(fds []int) {
	seen := make(map[int]struct{}, len(fds))
	for _, fd := range fds {
		if fd < 0 {
			continue
		}
		if _, ok := seen[fd]; ok {
			continue
		}
		seen[fd] = struct{}{}
		_ = syscall.Close(fd)
	}
}

func fdToConn(rawFD int) (net.Conn, error) {
	if rawFD < 0 {
		return nil, ErrInvalidFD
	}
	syscall.CloseOnExec(rawFD)
	f := os.NewFile(uintptr(rawFD), "dce-target")
	if f == nil {
		_ = syscall.Close(rawFD)
		return nil, ErrInvalidFD
	}
	conn, err := net.FileConn(f)
	_ = f.Close()
	if err != nil {
		return nil, err
	}
	if _, ok := conn.(*net.UnixConn); !ok {
		_ = conn.Close()
		return nil, ErrInvalidControl
	}
	return conn, nil
}
