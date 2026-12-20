package route

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"v2raynew/engine/outbound"
)

const (
	testUUID      = "00000000-0000-4000-8000-000000000001"
	testPublicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
	testShortID   = "0123456789abcdef"
)

func testOutbound(name string) string {
	return fmt.Sprintf(`{"name":"%s","server":"192.0.2.5","port":443,"uuid":"%s","serverName":"www.example.org","publicKey":"%s","shortId":"%s","fingerprint":"chrome","flow":"xtls-rprx-vision"}`,
		name, testUUID, testPublicKey, testShortID)
}

func testConfigJSON(mtu int, upstream string, ttl int, outbounds, rules, defaultName string) string {
	return fmt.Sprintf(`{"version":2,"mtu":%d,"dns":{"upstream":"%s","ttl":%d},"outbounds":[%s],"rules":[%s],"default":"%s"}`,
		mtu, upstream, ttl, outbounds, rules, defaultName)
}

func basicConfig(upstream string, ttl int, rules string) string {
	return testConfigJSON(1500, upstream, ttl, testOutbound("primary"), rules, "primary")
}

func mustNew(t *testing.T, input string) *Engine {
	t.Helper()
	e, err := New(input)
	if err != nil {
		t.Fatalf("New failed: %v", err)
	}
	t.Cleanup(e.Close)
	return e
}

func mustNewWithDialer(t *testing.T, input string, d DialFunc) *Engine {
	t.Helper()
	e, err := NewWithDialer(input, d)
	if err != nil {
		t.Fatalf("NewWithDialer failed: %v", err)
	}
	t.Cleanup(e.Close)
	return e
}

func mustAddr(t *testing.T, s string) netip.Addr {
	t.Helper()
	a, err := netip.ParseAddr(s)
	if err != nil {
		t.Fatalf("ParseAddr(%q): %v", s, err)
	}
	return a
}

func socketPair(t *testing.T, typ int) (net.Conn, net.Conn) {
	t.Helper()
	fds, err := syscall.Socketpair(syscall.AF_UNIX, typ, 0)
	if err != nil {
		t.Fatalf("Socketpair: %v", err)
	}
	wrap := func(fd int) net.Conn {
		f := os.NewFile(uintptr(fd), "socketpair")
		c, err := net.FileConn(f)
		_ = f.Close()
		if err != nil {
			_ = syscall.Close(fd)
			t.Fatalf("FileConn: %v", err)
		}
		return c
	}
	return wrap(fds[0]), wrap(fds[1])
}

func buildDNSQuery(t *testing.T, id uint16, name string, qtype dnsmessage.Type) []byte {
	t.Helper()
	name = strings.TrimSuffix(name, ".") + "."
	n, err := dnsmessage.NewName(name)
	if err != nil {
		t.Fatalf("NewName: %v", err)
	}
	msg := dnsmessage.Message{
		Header: dnsmessage.Header{ID: id, RecursionDesired: true},
		Questions: []dnsmessage.Question{{
			Name:  n,
			Type:  qtype,
			Class: dnsmessage.ClassINET,
		}},
	}
	raw, err := msg.Pack()
	if err != nil {
		t.Fatalf("Pack: %v", err)
	}
	return raw
}

func unpackDNS(t *testing.T, raw []byte) dnsmessage.Message {
	t.Helper()
	var msg dnsmessage.Message
	if err := msg.Unpack(raw); err != nil {
		t.Fatalf("Unpack: %v", err)
	}
	return msg
}

func readTCPDNS(t *testing.T, c net.Conn) []byte {
	t.Helper()
	var prefix [2]byte
	if _, err := io.ReadFull(c, prefix[:]); err != nil {
		t.Fatalf("read DNS length: %v", err)
	}
	n := int(binary.BigEndian.Uint16(prefix[:]))
	buf := make([]byte, n)
	if _, err := io.ReadFull(c, buf); err != nil {
		t.Fatalf("read DNS body: %v", err)
	}
	return buf
}

func writeTCPDNS(t *testing.T, c net.Conn, msg []byte) {
	t.Helper()
	frame := make([]byte, 2+len(msg))
	binary.BigEndian.PutUint16(frame[:2], uint16(len(msg)))
	copy(frame[2:], msg)
	if _, err := c.Write(frame); err != nil {
		t.Fatalf("write TCP DNS: %v", err)
	}
}

type dnsMock struct {
	addr    string
	udp     *net.UDPConn
	tcp     net.Listener
	queries atomic.Int64
	closed  atomic.Bool
	handler func(q dnsmessage.Message, tcp bool) dnsmessage.Message
	done    chan struct{}
}

// startDNSMock runs a local UDP (and optionally TCP) DNS server. The handler
// receives the query and returns the response with ID/question filled in when
// not already set.
func startDNSMock(t *testing.T, handler func(q dnsmessage.Message, tcp bool) dnsmessage.Message) *dnsMock {
	t.Helper()
	udpConn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("ListenUDP: %v", err)
	}
	m := &dnsMock{
		addr:    udpConn.LocalAddr().String(),
		udp:     udpConn,
		handler: handler,
		done:    make(chan struct{}),
	}
	go m.serveUDP()
	t.Cleanup(func() {
		m.closed.Store(true)
		_ = m.udp.Close()
		if m.tcp != nil {
			_ = m.tcp.Close()
		}
		<-m.done
	})
	return m
}

func (m *dnsMock) enableTCP(t *testing.T) {
	t.Helper()
	ln, err := net.Listen("tcp", m.addr)
	if err != nil {
		t.Fatalf("Listen TCP on DNS mock: %v", err)
	}
	m.tcp = ln
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go m.serveTCPConn(c)
		}
	}()
}

func (m *dnsMock) serveUDP() {
	defer close(m.done)
	buf := make([]byte, 65535)
	for {
		n, peer, err := m.udp.ReadFromUDP(buf)
		if err != nil {
			return
		}
		m.queries.Add(1)
		var q dnsmessage.Message
		if err := q.Unpack(buf[:n]); err != nil || len(q.Questions) != 1 {
			continue
		}
		resp := m.handler(q, false)
		if resp.ID == 0 {
			resp.ID = q.ID
		}
		if len(resp.Questions) == 0 {
			resp.Questions = q.Questions
		}
		resp.Response = true
		raw, err := resp.Pack()
		if err != nil {
			continue
		}
		_, _ = m.udp.WriteToUDP(raw, peer)
	}
}

func (m *dnsMock) serveTCPConn(c net.Conn) {
	defer c.Close()
	for {
		var prefix [2]byte
		if _, err := io.ReadFull(c, prefix[:]); err != nil {
			return
		}
		n := int(binary.BigEndian.Uint16(prefix[:]))
		buf := make([]byte, n)
		if _, err := io.ReadFull(c, buf); err != nil {
			return
		}
		m.queries.Add(1)
		var q dnsmessage.Message
		if err := q.Unpack(buf); err != nil || len(q.Questions) != 1 {
			return
		}
		resp := m.handler(q, true)
		resp.ID = q.ID
		if len(resp.Questions) == 0 {
			resp.Questions = q.Questions
		}
		resp.Response = true
		raw, err := resp.Pack()
		if err != nil {
			return
		}
		out := make([]byte, 2+len(raw))
		binary.BigEndian.PutUint16(out[:2], uint16(len(raw)))
		copy(out[2:], raw)
		if _, err := c.Write(out); err != nil {
			return
		}
	}
}

func answerA(ip [4]byte, ttl uint32) func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
	return func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		if q.Questions[0].Type != dnsmessage.TypeA {
			return dnsmessage.Message{Header: dnsmessage.Header{RCode: dnsmessage.RCodeSuccess}}
		}
		return dnsmessage.Message{
			Header: dnsmessage.Header{RCode: dnsmessage.RCodeSuccess, Authoritative: true},
			Answers: []dnsmessage.Resource{{
				Header: dnsmessage.ResourceHeader{
					Name:  q.Questions[0].Name,
					Type:  dnsmessage.TypeA,
					Class: dnsmessage.ClassINET,
					TTL:   ttl,
				},
				Body: &dnsmessage.AResource{A: ip},
			}},
		}
	}
}

func answerAAAA(ip [16]byte, ttl uint32) func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
	return func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		if q.Questions[0].Type != dnsmessage.TypeAAAA {
			return dnsmessage.Message{Header: dnsmessage.Header{RCode: dnsmessage.RCodeSuccess}}
		}
		return dnsmessage.Message{
			Header: dnsmessage.Header{RCode: dnsmessage.RCodeSuccess, Authoritative: true},
			Answers: []dnsmessage.Resource{{
				Header: dnsmessage.ResourceHeader{
					Name:  q.Questions[0].Name,
					Type:  dnsmessage.TypeAAAA,
					Class: dnsmessage.ClassINET,
					TTL:   ttl,
				},
				Body: &dnsmessage.AAAAResource{AAAA: ip},
			}},
		}
	}
}

type captureDialer struct {
	mu     sync.Mutex
	calls  []dialCall
	connFn func(cfg string, network, target string) (net.Conn, error)
}

type dialCall struct {
	outbound string
	network  string
	target   string
}

func (d *captureDialer) dial(_ context.Context, cfg outbound.Config, network, target string) (net.Conn, error) {
	d.mu.Lock()
	d.calls = append(d.calls, dialCall{outbound: cfg.Name, network: network, target: target})
	fn := d.connFn
	d.mu.Unlock()
	if fn != nil {
		return fn(cfg.Name, network, target)
	}
	return nil, fmt.Errorf("test dial refused")
}

func (d *captureDialer) callsCopy() []dialCall {
	d.mu.Lock()
	defer d.mu.Unlock()
	return append([]dialCall(nil), d.calls...)
}

// dialWithLocal forwards proxy UDP/TCP dials to a local test server.
func dialTo(addr string) func(cfg string, network, target string) (net.Conn, error) {
	return func(cfg string, network, target string) (net.Conn, error) {
		var d net.Dialer
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		return d.DialContext(ctx, network, addr)
	}
}
