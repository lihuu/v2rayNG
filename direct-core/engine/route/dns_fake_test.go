package route

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestDNSInterceptionUDPAndTCP(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 60))
	rules := `{"suffix":"example.cn","outbound":"direct"},{"domain":"deny.example","outbound":"reject"}`
	e := mustNew(t, basicConfig(mock.addr, 60, rules))

	getA := func(name string) netip.Addr {
		t.Helper()
		resp, err := e.handleDNSQuery(buildDNSQuery(t, 0x1234, name, dnsmessage.TypeA))
		if err != nil {
			t.Fatalf("handleDNSQuery: %v", err)
		}
		msg := unpackDNS(t, resp)
		if msg.RCode != dnsmessage.RCodeSuccess || len(msg.Answers) != 1 {
			t.Fatalf("unexpected DNS response for %s: %+v", name, msg)
		}
		if msg.Answers[0].Header.TTL != 60 {
			t.Fatalf("TTL = %d, want 60", msg.Answers[0].Header.TTL)
		}
		a, ok := msg.Answers[0].Body.(*dnsmessage.AResource)
		if !ok || msg.Answers[0].Header.Type != dnsmessage.TypeA {
			t.Fatalf("expected A answer")
		}
		addr := netip.AddrFrom4(a.A)
		if !fakeV4Prefix.Contains(addr) {
			t.Fatalf("A answer %v outside fake pool", addr)
		}
		return addr
	}
	getAAAA := func(name string) netip.Addr {
		t.Helper()
		resp, err := e.handleDNSQuery(buildDNSQuery(t, 0x2222, name, dnsmessage.TypeAAAA))
		if err != nil {
			t.Fatalf("handleDNSQuery AAAA: %v", err)
		}
		msg := unpackDNS(t, resp)
		if msg.RCode != dnsmessage.RCodeSuccess || len(msg.Answers) != 1 {
			t.Fatalf("unexpected AAAA response: %+v", msg)
		}
		aaaa, ok := msg.Answers[0].Body.(*dnsmessage.AAAAResource)
		if !ok {
			t.Fatalf("expected AAAA answer")
		}
		addr := netip.AddrFrom16(aaaa.AAAA)
		if !fakeV6Prefix.Contains(addr) {
			t.Fatalf("AAAA answer %v outside fake pool", addr)
		}
		return addr
	}

	addr1 := getA("video.example.net")
	if addr2 := getA("VIDEO.EXAMPLE.NET."); addr2 != addr1 {
		t.Fatalf("stable mapping changed: %v != %v", addr1, addr2)
	}
	v6 := getAAAA("video.example.net")
	v4Slot, _ := fakeSlotFromAddr(addr1)
	v6Slot, _ := fakeSlotFromAddr(v6)
	if v4Slot != v6Slot {
		t.Fatalf("dual-stack slots differ: %d vs %d", v4Slot, v6Slot)
	}

	// Rejected domains and non-A/AAAA queries.
	for _, qtype := range []dnsmessage.Type{dnsmessage.TypeHTTPS, dnsmessage.TypeSVCB, dnsmessage.TypeMX} {
		raw := buildDNSQuery(t, 77, "video.example.net.", qtype)
		respRaw, err := e.handleDNSQuery(raw)
		if err != nil {
			t.Fatalf("query type %v: %v", qtype, err)
		}
		resp := unpackDNS(t, respRaw)
		if resp.RCode != dnsmessage.RCodeSuccess || len(resp.Answers) != 0 || len(resp.Authorities) != 0 || len(resp.Additionals) != 0 {
			t.Fatalf("query type %v leaked records: %+v", qtype, resp)
		}
	}
	denyRaw, err := e.handleDNSQuery(buildDNSQuery(t, 78, "deny.example.", dnsmessage.TypeA))
	if err != nil {
		t.Fatalf("deny query: %v", err)
	}
	deny := unpackDNS(t, denyRaw)
	if deny.RCode != dnsmessage.RCodeRefused || len(deny.Answers) != 0 {
		t.Fatalf("deny response = %+v", deny)
	}
	if mock.queries.Load() != 0 {
		t.Fatalf("intercepted DNS leaked %d upstream queries", mock.queries.Load())
	}

	// UDP interception through Serve.
	srv, cli := socketPair(t, syscall.SOCK_DGRAM)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- e.Serve(ctx, "udp", "192.0.2.53:53", srv) }()
	_ = cli.SetDeadline(time.Now().Add(3 * time.Second))
	if _, err := cli.Write(buildDNSQuery(t, 0x1111, "example.net.", dnsmessage.TypeA)); err != nil {
		t.Fatalf("udp dns write: %v", err)
	}
	buf := make([]byte, 65535)
	n, err := cli.Read(buf)
	if err != nil {
		t.Fatalf("udp dns read: %v", err)
	}
	msg := unpackDNS(t, buf[:n])
	if msg.ID != 0x1111 || msg.RCode != dnsmessage.RCodeSuccess || len(msg.Answers) != 1 {
		t.Fatalf("unexpected UDP DNS response: %+v", msg)
	}
	// Multiple questions -> FormatError rather than crash or leak.
	bad := buildDNSQuery(t, 0x1112, "example.net.", dnsmessage.TypeA)
	bad[4], bad[5] = 0, 2
	if _, err := cli.Write(bad); err != nil {
		t.Fatalf("udp bad dns write: %v", err)
	}
	n, err = cli.Read(buf)
	if err != nil {
		t.Fatalf("udp bad dns read: %v", err)
	}
	if m := unpackDNS(t, buf[:n]); m.RCode != dnsmessage.RCodeFormatError {
		t.Fatalf("bad query response = %+v", m)
	}
	cancel()
	if err := <-done; err != nil && !errors.Is(err, context.Canceled) {
		t.Fatalf("UDP DNS Serve error: %v", err)
	}
	_ = cli.Close()

	// TCP interception through Serve, including pipelined frames.
	tsrv, tcli := socketPair(t, syscall.SOCK_STREAM)
	tctx, tcancel := context.WithCancel(context.Background())
	tdone := make(chan error, 1)
	go func() { tdone <- e.Serve(tctx, "tcp", "192.0.2.53:53", tsrv) }()
	_ = tcli.SetDeadline(time.Now().Add(3 * time.Second))
	writeTCPDNS(t, tcli, buildDNSQuery(t, 0x3333, "example.net.", dnsmessage.TypeA))
	writeTCPDNS(t, tcli, buildDNSQuery(t, 0x3334, "deny.example.", dnsmessage.TypeA))
	r1 := unpackDNS(t, readTCPDNS(t, tcli))
	if r1.ID != 0x3333 || len(r1.Answers) != 1 {
		t.Fatalf("TCP DNS first response: %+v", r1)
	}
	r2 := unpackDNS(t, readTCPDNS(t, tcli))
	if r2.ID != 0x3334 || r2.RCode != dnsmessage.RCodeRefused {
		t.Fatalf("TCP DNS second response: %+v", r2)
	}
	_ = tcli.Close()
	if err := <-tdone; err != nil && !errors.Is(err, context.Canceled) {
		t.Fatalf("TCP DNS Serve error: %v", err)
	}
	tcancel()

	// Invalid TCP length must fail closed.
	bsrv, bcli := socketPair(t, syscall.SOCK_STREAM)
	bctx, bcancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer bcancel()
	bdone := make(chan error, 1)
	go func() { bdone <- e.Serve(bctx, "tcp", "192.0.2.53:53", bsrv) }()
	_, _ = bcli.Write([]byte{0, 5, 1, 2, 3, 4, 5})
	if err := <-bdone; err == nil {
		t.Fatal("expected error for short TCP DNS length")
	}
	_ = bcli.Close()
}

func TestFakePoolExpiryCapacityAndRestartSpread(t *testing.T) {
	now := time.Unix(1000, 0)
	clock := func() time.Time { return now }
	p, err := newFakePool(time.Second, clock)
	if err != nil {
		t.Fatal(err)
	}
	slotA, ok := p.allocate("a.example")
	if !ok {
		t.Fatal("allocate a failed")
	}
	// Active mapping is stable and refreshed.
	now = now.Add(500 * time.Millisecond)
	slotA2, ok := p.allocate("a.example")
	if !ok || slotA2 != slotA {
		t.Fatalf("active mapping changed: %d -> %d", slotA, slotA2)
	}
	now = now.Add(700 * time.Millisecond)
	if _, ok := p.lookupSlot(slotA); !ok {
		t.Fatal("refreshed mapping expired too early")
	}
	now = now.Add(2 * time.Second)
	if _, ok := p.lookupSlot(slotA); ok {
		t.Fatal("expired mapping still resolves")
	}
	// Expired slot must never be reassigned to another domain.
	slotB, ok := p.allocate("b.example")
	if !ok {
		t.Fatal("allocate b failed")
	}
	if slotB == slotA {
		t.Fatalf("expired slot %d reused by another domain", slotA)
	}

	p.mu.Lock()
	p.maxEntries = 1
	p.mu.Unlock()
	if _, ok := p.allocate("c.example"); ok {
		t.Fatal("expected pool capacity exhaustion")
	}

	// A fresh engine gets a random starting slot so a restart does not
	// immediately reuse old addresses.
	firsts := make(map[uint32]bool)
	for i := 0; i < 8; i++ {
		q, err := newFakePool(time.Minute, time.Now)
		if err != nil {
			t.Fatal(err)
		}
		s, ok := q.allocate("same.example")
		if !ok {
			t.Fatal("allocate restart sample failed")
		}
		firsts[s] = true
	}
	if len(firsts) < 2 {
		t.Fatal("fake allocation start is not randomized across engines")
	}
}

func TestFakeAddressesAreNeverOverriddenByCIDRAndUnknownRejected(t *testing.T) {
	var dialer captureDialer
	rules := `{"suffix":"example.test","outbound":"primary"},{"cidr":"198.18.0.0/15","outbound":"direct"},{"cidr":"fd00:198:18::/96","outbound":"direct"}`
	e := mustNewWithDialer(t, basicConfig("192.0.2.53:53", 60, rules), dialer.dial)

	// Query to allocate a fake address.
	respRaw, err := e.handleDNSQuery(buildDNSQuery(t, 1, "proxy.example.test.", dnsmessage.TypeA))
	if err != nil {
		t.Fatal(err)
	}
	resp := unpackDNS(t, respRaw)
	a := resp.Answers[0].Body.(*dnsmessage.AResource).A
	fakeHost := netip.AddrFrom4(a).String()

	// Route fake reverse by domain, ignoring the overlapping CIDR direct rule.
	local, peer := net.Pipe()
	defer peer.Close()
	err = e.Serve(context.Background(), "tcp", net.JoinHostPort(fakeHost, "443"), local)
	if err == nil {
		t.Fatal("expected dialer error")
	}
	calls := dialer.callsCopy()
	if len(calls) != 1 {
		t.Fatalf("got %d dial calls, want 1", len(calls))
	}
	if calls[0].outbound != "primary" || calls[0].target != "proxy.example.test:443" {
		t.Fatalf("unexpected fake reverse dial: %+v", calls[0])
	}

	// Unknown synthetic address (both families) is rejected, not CIDR direct.
	for _, target := range []string{"198.18.200.1:80", "[fd00:198:18::1]:80"} {
		local, peer := net.Pipe()
		err := e.Serve(context.Background(), "tcp", target, local)
		if !errors.Is(err, errRejected) {
			t.Fatalf("unknown fake %s: got %v, want rejected", target, err)
		}
		_ = peer.Close()
	}
	if len(dialer.callsCopy()) != 1 {
		t.Fatalf("unknown fake target triggered dial")
	}

	// Expired mapping is rejected even though the same IP was allocated.
	now := time.Now()
	e.fake.now = func() time.Time { return now }
	if _, ok := e.fake.allocate("expired.example.test"); !ok {
		t.Fatal("allocate expired example failed")
	}
	slot := uint32(0)
	e.fake.mu.Lock()
	slot = e.fake.domains["expired.example.test"]
	e.fake.mu.Unlock()
	expiredAddr := fakeV4Addr(slot).String()
	now = now.Add(2 * time.Minute)
	local2, peer2 := net.Pipe()
	err = e.Serve(context.Background(), "tcp", net.JoinHostPort(expiredAddr, "80"), local2)
	if !errors.Is(err, errRejected) {
		t.Fatalf("expired fake: got %v, want rejected", err)
	}
	_ = peer2.Close()
}

func TestDNSConcurrentMapping(t *testing.T) {
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, ""))
	const n = 64
	names := make([]string, n)
	addrs := make([]netip.Addr, n)
	for i := 0; i < n; i++ {
		names[i] = "host" + string(rune('a'+i%26)) + "-" + string(rune('0'+i/26)) + ".example"
	}
	var wg sync.WaitGroup
	errCh := make(chan error, n)
	for i := 0; i < n; i++ {
		i := i
		wg.Add(1)
		go func() {
			defer wg.Done()
			raw, err := e.handleDNSQuery(buildDNSQuery(t, uint16(i+1), names[i]+".", dnsmessage.TypeA))
			if err != nil {
				errCh <- err
				return
			}
			var msg dnsmessage.Message
			if err := msg.Unpack(raw); err != nil {
				errCh <- err
				return
			}
			if len(msg.Answers) != 1 {
				errCh <- errors.New("no answer")
				return
			}
			a := msg.Answers[0].Body.(*dnsmessage.AResource).A
			addrs[i] = netip.AddrFrom4(a)
		}()
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("concurrent DNS error: %v", err)
	}
	seen := make(map[netip.Addr]string)
	for i := 0; i < n; i++ {
		if prev, ok := seen[addrs[i]]; ok {
			t.Fatalf("address collision between %s and %s: %v", prev, names[i], addrs[i])
		}
		seen[addrs[i]] = names[i]
		slot, ok := fakeSlotFromAddr(addrs[i])
		if !ok {
			t.Fatalf("answer %v not in fake range", addrs[i])
		}
		got, ok := e.fake.lookupSlot(slot)
		if !ok || got != names[i] {
			t.Fatalf("reverse lookup slot %d = %q, want %q", slot, got, names[i])
		}
	}
}

func TestDirectResolverCacheValidationAndTruncatedTCP(t *testing.T) {
	// Cache respects upstream TTL and expires using the resolver clock.
	var nowMu sync.Mutex
	now := time.Unix(2000, 0)
	clock := func() time.Time {
		nowMu.Lock()
		defer nowMu.Unlock()
		return now
	}
	advance := func(d time.Duration) {
		nowMu.Lock()
		now = now.Add(d)
		nowMu.Unlock()
	}
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 1))
	r := newDirectResolver(mock.addr, 0, clock)
	addrs, err := r.lookup(context.Background(), "cache.invalid", dnsmessage.TypeA)
	if err != nil || len(addrs) != 1 || addrs[0] != netip.MustParseAddr("127.0.0.1") {
		t.Fatalf("lookup = %v, %v", addrs, err)
	}
	if _, err := r.lookup(context.Background(), "cache.invalid", dnsmessage.TypeA); err != nil {
		t.Fatal(err)
	}
	if got := mock.queries.Load(); got != 1 {
		t.Fatalf("cache miss: %d upstream queries", got)
	}
	advance(2 * time.Second)
	if _, err := r.lookup(context.Background(), "cache.invalid", dnsmessage.TypeA); err != nil {
		t.Fatal(err)
	}
	if got := mock.queries.Load(); got != 2 {
		t.Fatalf("expired cache not refreshed: %d upstream queries", got)
	}

	// Wrong ID, wrong question and unrelated owner records must be rejected.
	responders := map[string]func(q dnsmessage.Message) []byte{
		"wrong id": func(q dnsmessage.Message) []byte {
			resp := answerA([4]byte{127, 0, 0, 1}, 60)(q, false)
			resp.ID = q.ID + 1
			resp.Questions = q.Questions
			resp.Response = true
			raw, _ := resp.Pack()
			return raw
		},
		"wrong question": func(q dnsmessage.Message) []byte {
			resp := answerA([4]byte{127, 0, 0, 1}, 60)(q, false)
			resp.ID = q.ID
			other, _ := dnsmessage.NewName("other.invalid.")
			resp.Questions = []dnsmessage.Question{{Name: other, Type: q.Questions[0].Type, Class: dnsmessage.ClassINET}}
			resp.Response = true
			raw, _ := resp.Pack()
			return raw
		},
		"unrelated owner": func(q dnsmessage.Message) []byte {
			resp := answerA([4]byte{127, 0, 0, 1}, 60)(q, false)
			resp.ID = q.ID
			resp.Questions = q.Questions
			resp.Response = true
			other, _ := dnsmessage.NewName("evil.invalid.")
			resp.Answers[0].Header.Name = other
			raw, _ := resp.Pack()
			return raw
		},
		"wrong answer type": func(q dnsmessage.Message) []byte {
			resp := answerAAAA([16]byte{15: 1}, 60)(q, false)
			resp.ID = q.ID
			resp.Questions = q.Questions
			resp.Response = true
			raw, _ := resp.Pack()
			return raw
		},
	}
	for name, respond := range responders {
		t.Run(name, func(t *testing.T) {
			addr := startRawUDPServer(t, respond)
			rr := newDirectResolver(addr, 0, nil)
			if _, err := rr.lookup(context.Background(), "bad.invalid", dnsmessage.TypeA); err == nil {
				t.Fatalf("expected error for %s", name)
			}
		})
	}

	// Truncated UDP response triggers TCP retry against the same literal IP.
	dnsMock := startDNSMock(t, func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		if !tcp {
			return dnsmessage.Message{Header: dnsmessage.Header{Truncated: true, RCode: dnsmessage.RCodeSuccess}}
		}
		return answerA([4]byte{127, 0, 0, 2}, 60)(q, true)
	})
	dnsMock.enableTCP(t)
	rr := newDirectResolver(dnsMock.addr, 0, nil)
	addrs, err = rr.lookup(context.Background(), "truncated.invalid", dnsmessage.TypeA)
	if err != nil {
		t.Fatalf("truncated TCP retry failed: %v", err)
	}
	if len(addrs) != 1 || addrs[0] != netip.MustParseAddr("127.0.0.2") {
		t.Fatalf("got %v, want 127.0.0.2", addrs)
	}
	if dnsMock.queries.Load() < 2 {
		t.Fatalf("expected UDP and TCP queries, got %d", dnsMock.queries.Load())
	}
}

func TestResolverFollowsCNAME(t *testing.T) {
	mock := startDNSMock(t, func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		qn := q.Questions[0].Name
		target, _ := dnsmessage.NewName("real.invalid.")
		return dnsmessage.Message{
			Header: dnsmessage.Header{RCode: dnsmessage.RCodeSuccess, Authoritative: true},
			Answers: []dnsmessage.Resource{
				{
					Header: dnsmessage.ResourceHeader{Name: qn, Type: dnsmessage.TypeCNAME, Class: dnsmessage.ClassINET, TTL: 3},
					Body:   &dnsmessage.CNAMEResource{CNAME: target},
				},
				{
					Header: dnsmessage.ResourceHeader{Name: target, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 30},
					Body:   &dnsmessage.AResource{A: [4]byte{127, 0, 0, 3}},
				},
				{
					Header: dnsmessage.ResourceHeader{Name: target, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 30},
					Body:   &dnsmessage.AResource{A: [4]byte{198, 18, 0, 7}},
				},
			},
		}
	})
	r := newDirectResolver(mock.addr, 0, nil)
	addrs, ttl, err := r.query(context.Background(), "alias.invalid", dnsmessage.TypeA)
	if ttl != 3*time.Second {
		t.Fatalf("alias TTL = %s, want 3s", ttl)
	}
	if err != nil || len(addrs) != 1 || addrs[0] != netip.MustParseAddr("127.0.0.3") {
		t.Fatalf("CNAME lookup = %v, %v", addrs, err)
	}
}

func startRawUDPServer(t *testing.T, respond func(q dnsmessage.Message) []byte) string {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		buf := make([]byte, 65535)
		for {
			n, peer, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			var q dnsmessage.Message
			if err := q.Unpack(buf[:n]); err != nil || len(q.Questions) != 1 {
				continue
			}
			raw := respond(q)
			if len(raw) == 0 {
				continue
			}
			_, _ = conn.WriteToUDP(raw, peer)
		}
	}()
	t.Cleanup(func() {
		_ = conn.Close()
		<-done
	})
	return conn.LocalAddr().String()
}

func TestDNSResponseHasNoUnexpectedBytes(t *testing.T) {
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, `{"domain":"deny.example","outbound":"reject"}`))
	raw, err := e.handleDNSQuery(buildDNSQuery(t, 9, "deny.example.", dnsmessage.TypeAAAA))
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(raw[:2], []byte{0, 9}) || binary.BigEndian.Uint16(raw[:2]) != 9 {
		t.Fatalf("response ID mismatch")
	}
}

func TestReclaimExpiredWithoutRecycling(t *testing.T) {
	now := time.Now()
	p, _ := newFakePool(time.Second, func() time.Time { return now })
	p.maxEntries = 1
	p.cursor = fakePoolSize - 1
	a, ok := p.allocate("a.test")
	if !ok {
		t.Fatal("first allocation")
	}
	now = now.Add(time.Second)
	b, ok := p.allocate("b.test")
	if !ok || b != 0 || a == b {
		t.Fatal("expired entry blocked allocation or recycled IP")
	}
	if _, ok := p.lookupSlot(a); ok {
		t.Fatal("stale address")
	}
	p.issued = fakePoolSize
	now = now.Add(time.Second)
	if _, ok := p.allocate("c.test"); ok {
		t.Fatal("recycled exhausted pool")
	}
}
