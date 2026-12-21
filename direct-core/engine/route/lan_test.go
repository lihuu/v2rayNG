package route

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"strings"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func lanRuleBlockForTest() string {
	return strings.Join([]string{
		"IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
		"IP-CIDR,172.16.0.0/12,DIRECT,no-resolve",
		"IP-CIDR,192.168.0.0/16,DIRECT,no-resolve",
		"IP-CIDR,169.254.0.0/16,DIRECT,no-resolve",
		"IP-CIDR6,fc00::/7,DIRECT,no-resolve",
		"IP-CIDR6,fe80::/10,DIRECT,no-resolve",
	}, "\n") + "\n"
}

func TestLanDirectBlockMatchesOnlyRequiredLANRanges(t *testing.T) {
	e := mustNew(t, baseTextConfig(lanRuleBlockForTest()+"FINAL,primary\n", ""))

	direct := []string{
		"10.0.0.0", "10.255.255.255",
		"172.16.0.0", "172.31.255.255",
		"192.168.0.0", "192.168.255.255",
		"169.254.0.0", "169.254.255.255",
		"fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
		"fe80::", "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
	}
	for _, raw := range direct {
		if d := e.matchIP(mustAddr(t, raw)); d.kind != actionDirect {
			t.Fatalf("LAN IP %s = %v, want direct", raw, d.kind)
		}
	}

	notDirect := []string{
		"9.255.255.255", "11.0.0.0",
		"172.15.255.255", "172.32.0.0",
		"192.167.255.255", "192.169.0.0",
		"169.253.255.255", "169.255.0.0",
		"100.64.0.1", "100.127.255.254", // CGNAT must stay default proxy.
		"224.0.0.1", "239.255.255.255", "255.255.255.255",
		"8.8.8.8", "192.0.2.1",
		"fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
		"fe7f:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
		"fec0::1", "2001:db8::1", "ff02::1", "::1",
	}
	for _, raw := range notDirect {
		d := e.matchIPConn(mustAddr(t, raw), "tcp", 443)
		if d.kind != actionProxy || d.proxy.Name != "primary" {
			t.Fatalf("non-LAN IP %s = kind=%v proxy=%q, want default proxy primary",
				raw, d.kind, d.proxy.Name)
		}
	}
}

func TestLanDirectBlockPriorityAndNativePlanOrdering(t *testing.T) {
	ruleText := strings.Join([]string{
		"DOMAIN,router.lan,REJECT",
		"IP-CIDR,192.168.1.10/32,REJECT,no-resolve",
		"IP-CIDR,192.168.1.11/32,primary,no-resolve",
	}, "\n") + "\n" + lanRuleBlockForTest() + "FINAL,primary\n"
	e := mustNew(t, baseTextConfig(ruleText, ""))

	if d := e.matchDomain("router.lan"); d.kind != actionReject {
		t.Fatalf("explicit exact domain REJECT lost priority: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "192.168.1.10"), "tcp", 443); d.kind != actionReject {
		t.Fatalf("explicit exact IP REJECT lost priority: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "192.168.1.11"), "tcp", 443); d.kind != actionProxy || d.proxy.Name != "primary" {
		t.Fatalf("explicit exact IP proxy lost priority: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "192.168.2.1"), "tcp", 443); d.kind != actionDirect {
		t.Fatalf("unmatched LAN IP did not hit LAN block: %+v", d)
	}

	plan := e.NativePlan()
	lines := strings.Split(strings.TrimSuffix(plan, "\n"), "\n")
	if len(lines) > MaxNativePlanLines {
		t.Fatalf("NativePlan has %d lines, max %d", len(lines), MaxNativePlanLines)
	}
	if len(lines) < 11 {
		t.Fatalf("NativePlan unexpectedly short: %q", plan)
	}
	if lines[0] != "direct-v1 1500 reject" ||
		lines[1] != "any 198.18.0.0/15 reject" ||
		lines[2] != "any fd00:198:18::/96 reject" {
		t.Fatalf("NativePlan header/fake rejects changed: %q", strings.Join(lines[:3], " | "))
	}
	indexOf := func(want string) int {
		for i, line := range lines {
			if line == want {
				return i
			}
		}
		t.Fatalf("NativePlan missing %q:\n%s", want, plan)
		return -1
	}
	fakeV4 := indexOf("any 198.18.0.0/15 reject")
	fakeV6 := indexOf("any fd00:198:18::/96 reject")
	explicitReject := indexOf("any 192.168.1.10/32 reject")
	lan := []int{
		indexOf("any 10.0.0.0/8 direct"),
		indexOf("any 172.16.0.0/12 direct"),
		indexOf("any 192.168.0.0/16 direct"),
		indexOf("any 169.254.0.0/16 direct"),
		indexOf("any fc00::/7 direct"),
		indexOf("any fe80::/10 direct"),
	}
	for _, i := range lan {
		if fakeV4 >= i || fakeV6 >= i {
			t.Fatalf("fake-pool reject must precede LAN direct line: %q", plan)
		}
		if explicitReject >= i {
			t.Fatalf("explicit REJECT must precede LAN direct line: %q", plan)
		}
	}
	if explicitReject >= indexOf("any 192.168.1.11/32 reject") {
		t.Fatalf("explicit IP rule order changed: %q", plan)
	}
}

func TestLanDirectBlockFakeIPv4IPv6ReverseOrFailClosed(t *testing.T) {
	ruleText := strings.Join([]string{
		"DOMAIN,proxy.example,primary",
		"DOMAIN,lan.example,DIRECT",
	}, "\n") + "\n" + lanRuleBlockForTest() + "FINAL,primary\n"
	var dialer captureDialer
	e := mustNewWithDialer(t, baseTextConfig(ruleText, ""), dialer.dial)

	fakeFor := func(name string, qtype dnsmessage.Type) netip.Addr {
		t.Helper()
		raw, err := e.handleDNSQuery(buildDNSQuery(t, 0x5100, name+".", qtype))
		if err != nil {
			t.Fatalf("DNS %s %v: %v", name, qtype, err)
		}
		msg := unpackDNS(t, raw)
		if msg.RCode != dnsmessage.RCodeSuccess || len(msg.Answers) != 1 {
			t.Fatalf("DNS %s %v response = %+v", name, qtype, msg)
		}
		switch qtype {
		case dnsmessage.TypeA:
			a, ok := msg.Answers[0].Body.(*dnsmessage.AResource)
			if !ok {
				t.Fatalf("%s A body = %T", name, msg.Answers[0].Body)
			}
			addr := netip.AddrFrom4(a.A)
			if !fakeV4Prefix.Contains(addr) {
				t.Fatalf("%s A = %v outside fake pool", name, addr)
			}
			return addr
		case dnsmessage.TypeAAAA:
			aaaa, ok := msg.Answers[0].Body.(*dnsmessage.AAAAResource)
			if !ok {
				t.Fatalf("%s AAAA body = %T", name, msg.Answers[0].Body)
			}
			addr := netip.AddrFrom16(aaaa.AAAA)
			if !fakeV6Prefix.Contains(addr) {
				t.Fatalf("%s AAAA = %v outside fake pool", name, addr)
			}
			return addr
		default:
			t.Fatalf("unexpected qtype %v", qtype)
			return netip.Addr{}
		}
	}

	fakeV4 := fakeFor("proxy.example", dnsmessage.TypeA)
	fakeV6 := fakeFor("proxy.example", dnsmessage.TypeAAAA)
	lanV6 := netip.MustParsePrefix("fc00::/7")
	if !lanV6.Contains(fakeV6) {
		t.Fatalf("test precondition: fake IPv6 %v not inside ULA fc00::/7", fakeV6)
	}

	// Allocated FakeIP v4/v6 must reverse to the domain identity, not match
	// the LAN CIDR that also contains the synthetic address range.
	for _, fake := range []netip.Addr{fakeV4, fakeV6} {
		ex, err := e.Explain(fake.String(), "tcp", 443)
		if err != nil {
			t.Fatalf("Explain fake %v: %v", fake, err)
		}
		if ex.ExpectedAction != "proxy" || ex.PolicyAlias != "primary" ||
			ex.SourceID != "ruleText" || ex.TopLine != 1 || !ex.Matched {
			t.Fatalf("fake %v did not restore domain identity: %+v", fake, ex)
		}
	}
	local, peer := net.Pipe()
	err := e.Serve(context.Background(), "tcp", net.JoinHostPort(fakeV6.String(), "443"), local)
	_ = peer.Close()
	if err == nil || errors.Is(err, errRejected) {
		t.Fatalf("Serve allocated fake IPv6 should use proxy dial, got %v", err)
	}
	calls := dialer.callsCopy()
	if len(calls) != 1 || calls[0].outbound != "primary" || calls[0].target != "proxy.example:443" {
		t.Fatalf("fake IPv6 dial = %+v", calls)
	}
	dialer.mu.Lock()
	dialer.calls = nil
	dialer.mu.Unlock()

	// An unknown synthetic address in the IPv6 pool overlaps the LAN ULA
	// block too, but must fail closed instead of going direct.
	unknownFakeV6 := netip.MustParseAddr("fd00:198:18::ffff:ffff")
	if !fakeV6Prefix.Contains(unknownFakeV6) || !lanV6.Contains(unknownFakeV6) {
		t.Fatalf("test precondition: %v should overlap both fake and LAN ranges", unknownFakeV6)
	}
	ex, err := e.Explain(unknownFakeV6.String(), "tcp", 443)
	if err != nil || ex.ExpectedAction != "reject" || ex.PolicyAlias != "REJECT" ||
		ex.SourceID != "fakeip" || !ex.Matched {
		t.Fatalf("unknown fake IPv6 Explain = %+v err=%v", ex, err)
	}
	local, peer = net.Pipe()
	err = e.Serve(context.Background(), "tcp", net.JoinHostPort(unknownFakeV6.String(), "443"), local)
	_ = peer.Close()
	if !errors.Is(err, errRejected) || len(dialer.callsCopy()) != 0 {
		t.Fatalf("unknown fake IPv6 Serve err=%v dials=%+v", err, dialer.callsCopy())
	}

	// A real ULA/ link-local address outside the FakeIP pool still hits the
	// literal LAN direct block.
	for _, raw := range []string{"fc12:3456::1", "fd12:3456::1", "fe80::1"} {
		ex, err := e.Explain(raw, "tcp", 443)
		if err != nil || ex.ExpectedAction != "direct" || ex.PolicyAlias != "DIRECT" || !ex.Matched {
			t.Fatalf("real LAN IPv6 %s Explain = %+v err=%v", raw, ex, err)
		}
	}
}
