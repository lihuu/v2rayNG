package route

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"v2raynew/engine/outbound"
)

func realQuery(t *testing.T) dnsmessage.Message {
	t.Helper()
	var q dnsmessage.Message
	if err := q.Unpack(buildDNSQuery(t, 123, "real.example", dnsmessage.TypeA)); err != nil {
		t.Fatal(err)
	}
	return q
}

func realTestAnswer(raw []byte, mutate func(*dnsmessage.Message)) ([]byte, error) {
	var resp dnsmessage.Message
	if err := resp.Unpack(raw); err != nil {
		return nil, err
	}
	resp.Response = true
	alias, _ := dnsmessage.NewName("alias.example.")
	other, _ := dnsmessage.NewName("other.example.")
	resp.Answers = []dnsmessage.Resource{
		{Header: dnsmessage.ResourceHeader{Name: resp.Questions[0].Name, Type: dnsmessage.TypeCNAME, Class: dnsmessage.ClassINET, TTL: 17}, Body: &dnsmessage.CNAMEResource{CNAME: alias}},
		{Header: dnsmessage.ResourceHeader{Name: alias, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 60}, Body: &dnsmessage.AResource{A: [4]byte{192, 0, 2, 7}}},
		{Header: dnsmessage.ResourceHeader{Name: other, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 1}, Body: &dnsmessage.AResource{A: [4]byte{192, 0, 2, 8}}},
	}
	if mutate != nil {
		mutate(&resp)
	}
	return resp.Pack()
}

func TestRealDNSValidatedAnswers(t *testing.T) {
	q := realQuery(t)
	assoc := newRealIPAssociations(nil)
	raw, err := resolveRealDNS(context.Background(), q, "real.example", 30*time.Second, assoc, func(_ context.Context, raw []byte) ([]byte, error) { return realTestAnswer(raw, nil) })
	if err != nil {
		t.Fatal(err)
	}
	var resp dnsmessage.Message
	if err := resp.Unpack(raw); err != nil {
		t.Fatal(err)
	}
	if resp.ID != q.ID || len(resp.Questions) != 1 || resp.Questions[0] != q.Questions[0] || len(resp.Answers) != 1 || resp.Answers[0].Header.Name != q.Questions[0].Name || resp.Answers[0].Header.TTL != 17 {
		t.Fatalf("wrong response: %+v", resp)
	}
	if name, ok := assoc.lookup(netip.MustParseAddr("192.0.2.7")); !ok || name != "real.example" {
		t.Fatalf("wrong association: %q %v", name, ok)
	}
	if _, ok := assoc.lookup(netip.MustParseAddr("192.0.2.8")); ok {
		t.Fatal("unrelated answer cached")
	}
}

func TestRealDNSMalformedResponse(t *testing.T) {
	for name, mutation := range map[string]func(*dnsmessage.Message){
		"id":        func(r *dnsmessage.Message) { r.ID++ },
		"question":  func(r *dnsmessage.Message) { r.Questions[0].Type = dnsmessage.TypeAAAA },
		"cycle":     func(r *dnsmessage.Message) { r.Answers[0].Body = &dnsmessage.CNAMEResource{CNAME: r.Questions[0].Name} },
		"truncated": func(r *dnsmessage.Message) { r.Truncated = true },
	} {
		t.Run(name, func(t *testing.T) {
			assoc := newRealIPAssociations(nil)
			_, err := resolveRealDNS(context.Background(), realQuery(t), "real.example", 30*time.Second, assoc, func(_ context.Context, raw []byte) ([]byte, error) { return realTestAnswer(raw, mutation) })
			if err == nil {
				t.Fatal("accepted malformed packet")
			}
			if len(assoc.entries) != 0 {
				t.Fatal("cached malformed reply")
			}
		})
	}
}

func TestRealDNSProxyTransport(t *testing.T) {
	var called int
	e := &Engine{ttl: 30 * time.Second, dialer: func(_ context.Context, cfg outbound.Config, network, target string) (net.Conn, error) {
		called++
		if network != "tcp" || target != "192.0.2.53:53" {
			t.Errorf("unexpected dial %s %s", network, target)
		}
		client, server := net.Pipe()
		go func() {
			defer server.Close()
			var prefix [2]byte
			if _, err := io.ReadFull(server, prefix[:]); err != nil {
				return
			}
			packet := make([]byte, binary.BigEndian.Uint16(prefix[:]))
			if _, err := io.ReadFull(server, packet); err != nil {
				return
			}
			answer, err := realTestAnswer(packet, nil)
			if err != nil {
				return
			}
			binary.BigEndian.PutUint16(prefix[:], uint16(len(answer)))
			_, _ = server.Write(append(prefix[:], answer...))
		}()
		return client, nil
	}}
	q := realQuery(t)
	if _, err := e.realDNSAnswer(context.Background(), q, "real.example", destination{kind: actionProxy}, "192.0.2.53:53", nil); err != nil {
		t.Fatal(err)
	}
	if called != 1 {
		t.Fatalf("called %d times", called)
	}
	if _, err := e.realDNSAnswer(context.Background(), q, "real.example", destination{kind: actionProxy}, "resolver.example:53", nil); err == nil || called != 1 {
		t.Fatal("nonliteral proxy upstream accepted")
	}
	e.dialer = func(_ context.Context, _ outbound.Config, _, _ string) (net.Conn, error) {
		return nil, errors.New("offline")
	}
	if _, err := e.realDNSAnswer(context.Background(), q, "real.example", destination{kind: actionProxy}, "192.0.2.53:53", nil); err == nil {
		t.Fatal("proxy failure swallowed")
	}
	if _, err := e.realDNSAnswer(context.Background(), q, "real.example", destination{kind: actionDirect}, "192.0.2.53:53", nil); err == nil || called != 1 {
		t.Fatal("direct route unexpectedly used proxy")
	}
}

func TestRealIPAssociationExpiry(t *testing.T) {
	now := time.Unix(123456, 0)
	c := newRealIPAssociations(func() time.Time { return now })
	ip := netip.MustParseAddr("192.0.2.7")
	c.record(ip, "one.example", 10*time.Second)
	if name, ok := c.lookup(ip); !ok || name != "one.example" {
		t.Fatal("missing association")
	}
	c.record(ip, "two.example", 5*time.Second)
	if _, ok := c.lookup(ip); ok {
		t.Fatal("shared IP not ambiguous")
	}
	now = now.Add(6 * time.Second)
	if _, ok := c.lookup(ip); ok {
		t.Fatal("conflict forgotten early")
	}
	now = now.Add(5 * time.Second)
	c.record(ip, "two.example", 5*time.Second)
	if name, ok := c.lookup(ip); !ok || name != "two.example" {
		t.Fatal("expired conflicts should not poison new record")
	}
	now = now.Add(5 * time.Second)
	if _, ok := c.lookup(ip); ok {
		t.Fatal("expired mapping returned")
	}
}

func TestRealIPAssociationBounded(t *testing.T) {
	c := newRealIPAssociations(nil)
	for i := 0; i < maxRealIPAssociations+10; i++ {
		c.record(netip.AddrFrom4([4]byte{192, 0, byte(i >> 8), byte(i)}), "one.example", time.Minute)
	}
	if len(c.entries) != maxRealIPAssociations {
		t.Fatalf("cache size=%d", len(c.entries))
	}
	ip := netip.MustParseAddr("192.0.0.1")
	c.record(ip, "two.example", time.Minute)
	if _, ok := c.lookup(ip); ok {
		t.Fatal("full cache ignored ambiguity")
	}
}

func TestRealDNSDirectTransport(t *testing.T) {
	mock := startDNSMock(t, func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		query := q.Questions[0]
		q.Response = true
		if query.Type == dnsmessage.TypeAAAA {
			q.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: query.Name, Type: dnsmessage.TypeAAAA, Class: dnsmessage.ClassINET, TTL: 40}, Body: &dnsmessage.AAAAResource{AAAA: netip.MustParseAddr("2001:db8::7").As16()}}}
		}
		return q
	})
	e := &Engine{ttl: 30 * time.Second, resolver: newDirectResolver(mock.addr, 30*time.Second, nil), dialer: func(_ context.Context, _ outbound.Config, _, _ string) (net.Conn, error) {
		t.Error("direct DNS used proxy")
		return nil, errors.New("unexpected")
	}}
	q := realQuery(t)
	q.Questions[0].Type = dnsmessage.TypeAAAA
	assoc := newRealIPAssociations(nil)
	raw, err := e.realDNSAnswer(context.Background(), q, "real.example", destination{kind: actionDirect}, "unused", assoc)
	if err != nil {
		t.Fatal(err)
	}
	var resp dnsmessage.Message
	if err := resp.Unpack(raw); err != nil {
		t.Fatal(err)
	}
	if len(resp.Answers) != 1 || resp.Answers[0].Header.TTL != 30 {
		t.Fatal("wrong direct answer")
	}
	if name, ok := assoc.lookup(netip.MustParseAddr("2001:db8::7")); !ok || name != "real.example" {
		t.Fatal("missing IPv6 association")
	}
}
