package route

import (
	"net/netip"
	"strings"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func TestHybridDNSDirectRealProxyFakeAndMixedPreservesIdentity(t *testing.T) {
	mock := startDNSMock(t, func(q dnsmessage.Message, tcp bool) dnsmessage.Message {
		if q.Questions[0].Type == dnsmessage.TypeAAAA {
			return answerAAAA(netip.MustParseAddr("2001:db8::7").As16(), 60)(q, tcp)
		}
		return answerA([4]byte{192, 0, 2, 7}, 60)(q, tcp)
	})
	rules := `{"domain":"direct.example","outbound":"direct"},{"domain":"deny.example","outbound":"reject"}`
	e := mustNew(t, basicConfig(mock.addr, 60, rules))
	defer e.Close()
	query := func(name string, typ dnsmessage.Type) dnsmessage.Message {
		t.Helper()
		raw, err := e.handleDNSQuery(buildDNSQuery(t, 1234, name, typ))
		if err != nil {
			t.Fatal(err)
		}
		return unpackDNS(t, raw)
	}
	a := query("direct.example", dnsmessage.TypeA)
	if a.RCode != dnsmessage.RCodeSuccess || len(a.Answers) != 1 {
		t.Fatalf("direct DNS: %+v", a)
	}
	ip := netip.AddrFrom4(a.Answers[0].Body.(*dnsmessage.AResource).A)
	if ip.String() != "192.0.2.7" {
		t.Fatalf("DIRECT returned %v instead of real IP", ip)
	}
	a6 := query("direct.example", dnsmessage.TypeAAAA)
	if a6.RCode != dnsmessage.RCodeSuccess || len(a6.Answers) != 1 || netip.AddrFrom16(a6.Answers[0].Body.(*dnsmessage.AAAAResource).AAAA).String() != "2001:db8::7" {
		t.Fatalf("DIRECT AAAA: %+v", a6)
	}
	for _, raw := range []string{"192.0.2.7", "2001:db8::7"} {
		d, err := e.decideConnection("tcp", raw, 443)
		if err != nil || d.dest.kind != actionDirect {
			t.Fatalf("DIRECT real IP %s: %+v %v", raw, d, err)
		}
	}
	for _, typ := range []dnsmessage.Type{dnsmessage.TypeA, dnsmessage.TypeAAAA} {
		proxy := query("proxy.example", typ)
		if len(proxy.Answers) != 1 {
			t.Fatalf("proxy: %+v", proxy)
		}
		var addr netip.Addr
		switch b := proxy.Answers[0].Body.(type) {
		case *dnsmessage.AResource:
			addr = netip.AddrFrom4(b.A)
		case *dnsmessage.AAAAResource:
			addr = netip.AddrFrom16(b.AAAA)
		}
		if !isFakeAddr(addr) {
			t.Fatalf("PROXY must return FakeIP: %s", addr)
		}
	}
	deny := query("deny.example", dnsmessage.TypeA)
	if deny.RCode != dnsmessage.RCodeRefused || len(deny.Answers) != 0 {
		t.Fatalf("REJECT query: %+v", deny)
	}
	if mock.queries.Load() != 2 {
		t.Fatalf("expected only direct A/AAAA upstream: %d", mock.queries.Load())
	}
}

func TestHybridDNSGenericRejectAndConditionalDomainExceptions(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{192, 0, 2, 8}, 60))
	rules := "MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\n" +
		"DOMAIN,mixed.example,primary,port=8443,network=tcp\n" +
		"DOMAIN,mixed.example,DIRECT\n" +
		"DOMAIN,direct.example,DIRECT\nFINAL,primary\n"
	cfg := strings.Replace(baseTextConfig(rules, ""), "192.0.2.53:53", mock.addr, 1)
	e := mustNew(t, cfg)
	defer e.Close()
	dns := func(name string) netip.Addr {
		t.Helper()
		raw, err := e.handleDNSQuery(buildDNSQuery(t, 1, name, dnsmessage.TypeA))
		if err != nil {
			t.Fatal(err)
		}
		resp := unpackDNS(t, raw)
		if len(resp.Answers) != 1 {
			t.Fatalf("%s: %+v", name, resp)
		}
		return netip.AddrFrom4(resp.Answers[0].Body.(*dnsmessage.AResource).A)
	}
	direct := dns("direct.example")
	if direct.String() != "192.0.2.8" {
		t.Fatalf("generic reject blocked real DNS: %v", direct)
	}
	d, err := e.decideConnection("udp", direct.String(), 443)
	if err != nil || d.dest.kind != actionReject {
		t.Fatalf("UDP restriction bypassed: %+v %v", d, err)
	}
	mixed := dns("mixed.example")
	if !isFakeAddr(mixed) {
		t.Fatalf("conditional proxy exception lost: %v", mixed)
	}
	d, err = e.decideConnection("tcp", mixed.String(), 8443)
	if err != nil || d.dest.kind != actionProxy {
		t.Fatalf("conditional route lost: %+v %v", d, err)
	}
	d, err = e.decideConnection("tcp", mixed.String(), 443)
	if err != nil || d.dest.kind != actionDirect {
		t.Fatalf("mixed direct route lost: %+v %v", d, err)
	}
}

func TestHybridDNSRejectsGatewaySyntheticAnswerForDirectName(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{198, 18, 0, 21}, 60))
	e := mustNew(t, basicConfig(mock.addr, 60, `{"domain":"direct.example","outbound":"direct"}`))
	defer e.Close()
	raw, err := e.handleDNSQuery(buildDNSQuery(t, 1, "direct.example", dnsmessage.TypeA))
	if err != nil {
		t.Fatal(err)
	}
	resp := unpackDNS(t, raw)
	if resp.RCode != dnsmessage.RCodeServerFailure || len(resp.Answers) != 0 {
		t.Fatalf("upstream fake leaked to DIRECT: %+v", resp)
	}
}

func TestHybridSharedDirectIPDoesNotFallBackToProxyOrBypassEarlierIPRule(t *testing.T) {
	for _, tt := range []struct {
		rules string
		want  actionKind
	}{
		{`{"domain":"one.example","outbound":"direct"},{"domain":"two.example","outbound":"direct"}`, actionDirect},
		{`{"domain":"one.example","outbound":"direct"},{"cidr":"192.0.2.9/32","outbound":"reject"},{"domain":"two.example","outbound":"direct"}`, actionReject},
	} {
		mock := startDNSMock(t, answerA([4]byte{192, 0, 2, 9}, 60))
		e := mustNew(t, basicConfig(mock.addr, 60, tt.rules))
		for _, name := range []string{"one.example", "two.example"} {
			raw, err := e.handleDNSQuery(buildDNSQuery(t, 1, name, dnsmessage.TypeA))
			if err != nil {
				t.Fatal(err)
			}
			resp := unpackDNS(t, raw)
			if len(resp.Answers) != 1 || netip.AddrFrom4(resp.Answers[0].Body.(*dnsmessage.AResource).A).String() != "192.0.2.9" {
				t.Fatalf("%s: %+v", name, resp)
			}
		}
		d, err := e.decideConnection("tcp", "192.0.2.9", 443)
		if err != nil || d.dest.kind != tt.want {
			t.Fatalf("shared real address decision %+v %v want %v", d, err, tt.want)
		}
	}
}

func TestHybridDirectRoutingHintSurvivesSameSessionHandoverOnly(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{192, 0, 2, 10}, 60))
	cfg := basicConfig(mock.addr, 60, `{"domain":"direct.example","outbound":"direct"}`)
	e := mustNew(t, cfg)
	raw, err := e.handleDNSQuery(buildDNSQuery(t, 1, "direct.example", dnsmessage.TypeA))
	if err != nil || len(unpackDNS(t, raw).Answers) != 1 {
		t.Fatalf("DNS %v", err)
	}
	h := e.CaptureFakeIPHandover()
	e.Close()
	next := mustNew(t, cfg)
	next.AdoptFakeIPHandover(h)
	d, err := next.decideConnection("tcp", "192.0.2.10", 443)
	if err != nil || d.dest.kind != actionDirect {
		t.Fatalf("handover lost real-IP route: %+v %v", d, err)
	}
	fresh := mustNew(t, cfg)
	d, err = fresh.decideConnection("tcp", "192.0.2.10", 443)
	if err != nil || d.dest.kind != actionProxy {
		t.Fatalf("manual start reused old route: %+v %v", d, err)
	}
}
