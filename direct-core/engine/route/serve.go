package route

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const directDialTimeout = 10 * time.Second

// udpIdleTimeout is the inactivity limit for relayed UDP flows.
var udpIdleTimeout = 60 * time.Second

var (
	errRejected = errors.New("route: rejected")
	errClosed   = errors.New("route: engine closed")
)

type connSet struct {
	mu    sync.Mutex
	conns []net.Conn
}

func (s *connSet) add(c net.Conn) {
	s.mu.Lock()
	s.conns = append(s.conns, c)
	s.mu.Unlock()
}

func (s *connSet) closeAll() {
	s.mu.Lock()
	conns := append([]net.Conn(nil), s.conns...)
	s.mu.Unlock()
	for _, c := range conns {
		_ = c.Close()
	}
}

// Serve handles one local connection and blocks until it finishes, is
// cancelled, or the engine is closed. local is an AF_UNIX stream for TCP or a
// connected datagram socket for UDP. Serve always closes local before return.
func (e *Engine) Serve(ctx context.Context, network, target string, local net.Conn) error {
	if local == nil {
		return errors.New("route: nil local connection")
	}
	defer local.Close()
	if ctx == nil {
		ctx = context.Background()
	}
	if network != "tcp" && network != "udp" {
		e.diag.incInvalid()
		return errors.New("route: unsupported network")
	}
	e.diag.incServe(network)
	if e.isClosed() {
		return errClosed
	}

	host, portStr, err := net.SplitHostPort(target)
	if err != nil || host == "" {
		e.diag.incInvalid()
		return errors.New("route: invalid target")
	}
	port, ok := parsePort(portStr)
	if !ok {
		e.diag.incInvalid()
		return errors.New("route: invalid target port")
	}
	portStr = strconv.Itoa(port)

	serveCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	stopBase := context.AfterFunc(e.baseCtx, cancel)
	defer stopBase()

	sess := &connSet{}
	sess.add(local)
	if !e.addConn(local) {
		return errClosed
	}
	defer e.removeConn(local)
	defer sess.closeAll()

	watchDone := make(chan struct{})
	go func() {
		select {
		case <-serveCtx.Done():
			sess.closeAll()
		case <-watchDone:
		}
	}()
	defer close(watchDone)

	if port == 53 {
		if network == "tcp" {
			return e.serveDNSTCP(serveCtx, local)
		}
		return e.serveDNSUDP(serveCtx, local)
	}

	dec, err := e.decideConnection(network, host, port)
	if err != nil {
		if errors.Is(err, errRejected) {
			e.diag.incRoute(network, actionReject)
		}
		return err
	}
	if e.sniffing && network == "tcp" && (port == 80 || port == 443) && dec.haveDirectIP {
		addr := dec.directAddr
		if addr.IsGlobalUnicast() && !addr.IsPrivate() {
			name, replay := sniffTCP(serveCtx, local, 150*time.Millisecond, 16*1024)
			local = replay
			if name != "" {
				ipDecision := e.matchIPDecision(addr, network, port)
				domainDecision := e.matchDomainDecision(name, network, port, false)
				if domainDecision.order < ipDecision.order {
					ipDecision = domainDecision
				}
				dec.dest, dec.source, dec.matched = ipDecision.dest, ipDecision.source, ipDecision.matched
				// Sniffing is route-only. If a sniffed name disagrees with a
				// DNS association, never dial the different cached name.
				if dec.resolvedHost != name {
					dec.resolvedHost = addr.String()
				}
			}
		}
	}
	dest := dec.dest
	dialHost := dec.resolvedHost
	isDomain := dec.isDomain
	preferV4 := dec.preferV4
	directAddr := dec.directAddr
	haveDirectIP := dec.haveDirectIP

	var remote net.Conn
	switch dest.kind {
	case actionReject:
		e.diag.incRoute(network, actionReject)
		return errRejected
	case actionProxy:
		e.diag.incRoute(network, actionProxy)
		if serveCtx.Err() != nil {
			return serveCtx.Err()
		}
		dialer := e.currentDialer()
		targetAddr := net.JoinHostPort(dialHost, portStr)
		remote, err = dialer(serveCtx, dest.proxy, network, targetAddr)
		if err != nil {
			e.diag.incProxyDialErr(network, err)
			if serveCtx.Err() != nil {
				return serveCtx.Err()
			}
			return err
		}
		e.diag.incProxyDialOK(network)
	case actionDirect:
		e.diag.incRoute(network, actionDirect)
		if serveCtx.Err() != nil {
			return serveCtx.Err()
		}
		if isDomain {
			remote, err = e.dialDirectDomain(serveCtx, network, dialHost, portStr, preferV4)
		} else if haveDirectIP {
			remote, err = dialDirectAddr(serveCtx, network, directAddr, portStr)
		} else {
			return errors.New("route: missing direct address")
		}
		if err != nil {
			if serveCtx.Err() != nil {
				return serveCtx.Err()
			}
			return err
		}
	default:
		e.diag.incInvalid()
		return errors.New("route: invalid route action")
	}
	if remote == nil {
		return errors.New("route: dial returned nil connection")
	}
	if !e.addConn(remote) {
		_ = remote.Close()
		return errClosed
	}
	defer e.removeConn(remote)
	sess.add(remote)

	if e.isClosed() {
		return errClosed
	}
	var relayErr error
	if network == "tcp" {
		relayErr = relayTCP(serveCtx, local, remote, sess)
	} else {
		relayErr = relayUDP(serveCtx, local, remote, sess)
	}
	// Closing the engine may make relay I/O return EOF before the
	// asynchronous context cancellation is observed. Never report that
	// stopped connection as a successful relay.
	if e.isClosed() {
		relayErr = errClosed
	} else if err := serveCtx.Err(); err != nil {
		relayErr = err
	}
	if dest.kind == actionProxy {
		e.diag.incProxyRelay(network, relayErr)
	}
	return relayErr
}

func parsePort(s string) (int, bool) {
	if s == "" || len(s) > 5 {
		return 0, false
	}
	n := 0
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c < '0' || c > '9' {
			return 0, false
		}
		n = n*10 + int(c-'0')
	}
	if n < 1 || n > 65535 {
		return 0, false
	}
	return n, true
}

func (e *Engine) dialDirectDomain(ctx context.Context, network, domain, port string, preferV4 bool) (net.Conn, error) {
	types := [2]dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA}
	if !preferV4 {
		types[0], types[1] = types[1], types[0]
	}
	var lastErr error
	for _, qt := range types {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		addrs, err := e.resolver.lookup(ctx, domain, qt)
		if err != nil {
			lastErr = err
			continue
		}
		for _, addr := range addrs {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			conn, err := dialDirectAddr(ctx, network, addr, port)
			if err == nil {
				return conn, nil
			}
			lastErr = err
		}
	}
	if lastErr == nil {
		lastErr = errors.New("route: direct resolution failed")
	}
	return nil, lastErr
}

func dialDirectAddr(ctx context.Context, network string, addr netip.Addr, port string) (net.Conn, error) {
	if addr.Is4In6() {
		addr = addr.Unmap()
	}
	d := net.Dialer{Timeout: directDialTimeout}
	return d.DialContext(ctx, network, net.JoinHostPort(addr.String(), port))
}

func (e *Engine) serveDNSTCP(ctx context.Context, local net.Conn) error {
	var lenBuf [2]byte
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		if _, err := io.ReadFull(local, lenBuf[:]); err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		length := int(binary.BigEndian.Uint16(lenBuf[:]))
		if length < 12 {
			return errors.New("route: invalid DNS TCP message length")
		}
		msg := make([]byte, length)
		if _, err := io.ReadFull(local, msg); err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return errors.New("route: truncated DNS TCP message")
		}
		e.diag.incDNSQuery("tcp")
		resp, err := e.handleDNSQueryContext(ctx, msg)
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return err
		}
		if len(resp) > 65535 {
			return errors.New("route: DNS response too large")
		}
		binary.BigEndian.PutUint16(lenBuf[:], uint16(len(resp)))
		frame := make([]byte, 2+len(resp))
		copy(frame[:2], lenBuf[:])
		copy(frame[2:], resp)
		if err := writeAll(local, frame); err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return err
		}
	}
}

func (e *Engine) serveDNSUDP(ctx context.Context, local net.Conn) error {
	buf := make([]byte, 65535)
	idle := udpIdleTimeout
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		_ = local.SetReadDeadline(time.Now().Add(idle))
		n, err := local.Read(buf)
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				return nil
			}
			if errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		e.diag.incDNSQuery("udp")
		resp, err := e.handleDNSQueryContext(ctx, buf[:n])
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return err
		}
		if _, err := local.Write(resp); err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			return err
		}
	}
}

func writeAll(c net.Conn, b []byte) error {
	for len(b) > 0 {
		n, err := c.Write(b)
		if err != nil {
			return err
		}
		if n <= 0 {
			return io.ErrShortWrite
		}
		b = b[n:]
	}
	return nil
}

type closeWriter interface {
	CloseWrite() error
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(closeWriter); ok {
		_ = cw.CloseWrite()
	}
}

func relayTCP(ctx context.Context, local, remote net.Conn, sess *connSet) error {
	ch := make(chan error, 2)
	copyStream := func(dst, src net.Conn) error {
		_, err := io.Copy(dst, src)
		if err == nil {
			closeWrite(dst)
			return nil
		}
		return err
	}
	go func() { ch <- copyStream(remote, local) }()
	go func() { ch <- copyStream(local, remote) }()

	var firstErr error
	for i := 0; i < 2; i++ {
		err := <-ch
		if err != nil && !errors.Is(err, net.ErrClosed) && !errors.Is(err, io.EOF) {
			if firstErr == nil {
				firstErr = err
			}
			sess.closeAll()
		}
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if firstErr != nil {
		return firstErr
	}
	return nil
}

func relayUDP(ctx context.Context, local, remote net.Conn, sess *connSet) error {
	idle := udpIdleTimeout
	activity := make(chan struct{}, 1)
	stopTimer := make(chan struct{})
	timerDone := make(chan struct{})
	timedOut := make(chan struct{})

	go func() {
		defer close(timerDone)
		timer := time.NewTimer(idle)
		defer timer.Stop()
		for {
			select {
			case <-activity:
				if !timer.Stop() {
					select {
					case <-timer.C:
					default:
					}
				}
				timer.Reset(idle)
			case <-timer.C:
				close(timedOut)
				sess.closeAll()
				return
			case <-stopTimer:
				return
			}
		}
	}()
	defer func() {
		close(stopTimer)
		<-timerDone
	}()

	notify := func() {
		select {
		case activity <- struct{}{}:
		default:
		}
	}
	copyUDP := func(dst, src net.Conn) error {
		buf := make([]byte, 65535)
		for {
			n, err := src.Read(buf)
			if err != nil {
				if errors.Is(err, io.EOF) {
					return nil
				}
				return err
			}
			notify()
			if _, err := dst.Write(buf[:n]); err != nil {
				return err
			}
			notify()
		}
	}
	errCh := make(chan error, 2)
	go func() { errCh <- copyUDP(remote, local) }()
	go func() { errCh <- copyUDP(local, remote) }()

	err1 := <-errCh
	sess.closeAll()
	err2 := <-errCh

	if ctx.Err() != nil {
		return ctx.Err()
	}
	select {
	case <-timedOut:
		return nil
	default:
	}
	if err1 != nil && !errors.Is(err1, net.ErrClosed) {
		return err1
	}
	if err2 != nil && !errors.Is(err2, net.ErrClosed) {
		return err2
	}
	return nil
}
