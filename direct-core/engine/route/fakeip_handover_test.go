package route

import (
	"net/netip"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestFakeIPHandoverKeepsUnexpiredMappingsAndRechecksRules(t *testing.T) {
	old := mustNew(t, basicConfig("192.0.2.53:53", 60, `{"suffix":"example.test","outbound":"primary"}`))
	defer old.Close()
	now := time.Now()
	old.fake.now = func() time.Time { return now }
	raw, err := old.handleDNSQuery(buildDNSQuery(t, 1, "proxy.example.test.", dnsmessage.TypeA))
	if err != nil {
		t.Fatal(err)
	}
	ip := netip.AddrFrom4(unpackDNS(t, raw).Answers[0].Body.(*dnsmessage.AResource).A)
	handover := old.CaptureFakeIPHandover()
	old.Close()
	next := mustNew(t, basicConfig("192.0.2.53:53", 60, `{"suffix":"example.test","outbound":"direct"}`))
	defer next.Close()
	next.AdoptFakeIPHandover(handover)
	d, err := next.decideConnection("tcp", ip.String(), 443)
	if err != nil || d.dest.kind != actionDirect || d.resolvedHost != "proxy.example.test" {
		t.Fatalf("cached address must retain its name and use new rules: %+v %v", d, err)
	}
	now = now.Add(61 * time.Second)
	d, err = next.decideConnection("tcp", ip.String(), 443)
	if err != nil || d.dest.kind != actionReject {
		t.Fatalf("expired mapping must reject: %+v %v", d, err)
	}
	fresh := mustNew(t, basicConfig("192.0.2.53:53", 60, ""))
	defer fresh.Close()
	d, err = fresh.decideConnection("tcp", ip.String(), 443)
	if err != nil || d.dest.kind != actionReject {
		t.Fatalf("ordinary start must not retain mapping: %+v %v", d, err)
	}
}
