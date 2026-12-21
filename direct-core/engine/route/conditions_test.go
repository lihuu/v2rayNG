package route

import (
	"context"
	"net"
	"strings"
	"syscall"
	"testing"
)

func TestPortAndNetworkParsingBoundaries(t *testing.T) {
	validPorts := []string{"0", "53", "443", "0-65535", "80,443,8000-9000", " 80 , 443 - 445 "}
	for _, raw := range validPorts {
		if _, err := parsePortList(raw); err != nil {
			t.Fatalf("parsePortList(%q): %v", raw, err)
		}
	}
	invalidPorts := []string{
		"", " ", ",", "80,", ",80", "80,,81", "-1", "1-", "-1-2",
		"5-4", "65536", "1-65536", "abc", "0x10", "1--2", "1, 2, x",
	}
	for _, raw := range invalidPorts {
		if _, err := parsePortList(raw); err == nil {
			t.Fatalf("parsePortList(%q) unexpectedly succeeded", raw)
		}
	}
	ports, err := parsePortList("80,443,8000-8002")
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range []int{80, 443, 8000, 8001, 8002} {
		if !ports.matches(p) {
			t.Fatalf("port %d should match", p)
		}
	}
	for _, p := range []int{0, 79, 81, 442, 7999, 8003, 65535} {
		if ports.matches(p) {
			t.Fatalf("port %d should not match", p)
		}
	}
	all, err := parsePortList("0-65535")
	if err != nil || !all.matches(1) || !all.matches(65535) {
		t.Fatalf("0-65535 should cover all real ports: %v", err)
	}

	validNets := map[string]networkMask{
		"tcp":         networkTCP,
		"UDP":         networkUDP,
		"tcp,udp":     networkTCP | networkUDP,
		"udp, tcp":    networkTCP | networkUDP,
		"TCP,UDP,tcp": networkTCP | networkUDP,
	}
	for raw, want := range validNets {
		got, err := parseNetworkMask(raw)
		if err != nil || got != want {
			t.Fatalf("parseNetworkMask(%q) = %v, %v; want %v", raw, got, err, want)
		}
	}
	for _, raw := range []string{"", " ", "icmp", "any", "tcp,", ",udp", "tcp,icmp", "tcp udp"} {
		if _, err := parseNetworkMask(raw); err == nil {
			t.Fatalf("parseNetworkMask(%q) unexpectedly succeeded", raw)
		}
	}
}

func TestJSONRulePortNetworkAndFirstMatch(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("secondary")
	rules := strings.Join([]string{
		`{"domain":"strict.example","port":"443,8443-8444","network":"tcp","outbound":"secondary"}`,
		`{"suffix":"strict.example","outbound":"primary"}`,
		`{"cidr":"192.0.2.0/24","port":"53,443","network":"udp","outbound":"reject"}`,
		`{"cidr":"192.0.2.0/24","outbound":"direct"}`,
		`{"cidr":"2001:db8::/32","port":"443","network":"tcp","outbound":"secondary"}`,
		`{"port":"65530","network":"tcp,udp","outbound":"reject"}`,
	}, ",")
	e := mustNew(t, testConfigJSON(1500, "192.0.2.53:53", 60, outbounds, rules, "primary"))

	checkDomain := func(name, network string, port int, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchDomainConn(name, network, port)
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("domain %s %s/%d -> kind=%v proxy=%q; want kind=%v proxy=%q",
				name, network, port, d.kind, d.proxy.Name, kind, proxy)
		}
	}
	checkDomain("strict.example", "tcp", 443, actionProxy, "secondary")
	checkDomain("strict.example", "tcp", 8443, actionProxy, "secondary")
	checkDomain("strict.example", "tcp", 8444, actionProxy, "secondary")
	checkDomain("strict.example", "tcp", 80, actionProxy, "primary")
	checkDomain("strict.example", "udp", 443, actionProxy, "primary")
	checkDomain("sub.strict.example", "tcp", 443, actionProxy, "primary")
	// No connection context: only unconditional rules apply (DNS classification).
	checkDomain("strict.example", "", 0, actionProxy, "primary")
	checkDomain("other.example", "tcp", 65530, actionReject, "")

	checkIP := func(addr, network string, port int, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchIPConn(mustAddr(t, addr), network, port)
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("ip %s %s/%d -> kind=%v proxy=%q; want kind=%v proxy=%q",
				addr, network, port, d.kind, d.proxy.Name, kind, proxy)
		}
	}
	checkIP("192.0.2.9", "udp", 443, actionReject, "")
	checkIP("192.0.2.9", "udp", 8443, actionDirect, "")
	checkIP("192.0.2.9", "tcp", 443, actionDirect, "")
	checkIP("2001:db8::9", "tcp", 443, actionProxy, "secondary")
	checkIP("2001:db8::9", "tcp", 8443, actionProxy, "primary")
	checkIP("2001:db8::9", "udp", 443, actionProxy, "primary")
	checkIP("198.51.100.9", "tcp", 65530, actionReject, "")
	checkIP("198.51.100.9", "tcp", 443, actionProxy, "primary")

	// A matching reject on a port does not make DNS classify the whole domain as reject.
	e2 := mustNew(t, testConfigJSON(1500, "192.0.2.53:53", 60, testOutbound("primary"),
		`{"domain":"port-reject.example","port":"443","network":"udp","outbound":"reject"}`, "primary"))
	if d := e2.matchDomain("port-reject.example"); d.kind != actionProxy {
		t.Fatalf("port-only reject changed DNS classification: %+v", d)
	}
	if d := e2.matchDomainConn("port-reject.example", "udp", 443); d.kind != actionReject {
		t.Fatalf("port reject did not match UDP/443: %+v", d)
	}
}

func TestTextMatchRuleAndModifiersORAndAND(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("secondary")
	ruleText := strings.Join([]string{
		"MATCH,{\"domains\":[\"full:exact.example\",\"domain:suffix.example\",\"keyword:kw\",\"regexp:^r[0-9]+\\\\.example$\"],\"port\":\"443,8443-8444\",\"network\":\"tcp\"},secondary",
		"MATCH,{\"cidrs\":[\"192.0.2.0/24\",\"2001:db8::/32\"],\"port\":\"80,8080-8081\",\"network\":\"udp\"},DIRECT",
		"DOMAIN-SUFFIX,mod.example,REJECT,port=9000-9001,network=tcp,udp",
		"IP-CIDR,198.51.100.0/24,DIRECT,no-resolve,port=443,network=tcp",
		"MATCH,{\"port\":\"65530\",\"network\":\"udp\"},REJECT",
		"FINAL,primary",
	}, "\n")
	e := mustNew(t, textConfigWithOutbounds(outbounds, ruleText, ""))

	checkDomain := func(name, network string, port int, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchDomainConn(name, network, port)
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("domain %s %s/%d -> kind=%v proxy=%q; want kind=%v proxy=%q",
				name, network, port, d.kind, d.proxy.Name, kind, proxy)
		}
	}
	for _, name := range []string{"exact.example", "sub.suffix.example", "suffix.example", "xkw.example", "r12.example"} {
		checkDomain(name, "tcp", 443, actionProxy, "secondary")
		checkDomain(name, "tcp", 8444, actionProxy, "secondary")
		checkDomain(name, "tcp", 8445, actionProxy, "primary")
		checkDomain(name, "udp", 443, actionProxy, "primary")
	}
	checkDomain("sub.mod.example", "tcp", 9000, actionReject, "")
	checkDomain("sub.mod.example", "udp", 9001, actionReject, "")
	checkDomain("sub.mod.example", "tcp", 9002, actionProxy, "primary")
	checkDomain("any.example", "udp", 65530, actionReject, "")
	checkDomain("any.example", "tcp", 65530, actionProxy, "primary")

	checkIP := func(addr, network string, port int, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchIPConn(mustAddr(t, addr), network, port)
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("ip %s %s/%d -> kind=%v proxy=%q; want kind=%v proxy=%q",
				addr, network, port, d.kind, d.proxy.Name, kind, proxy)
		}
	}
	checkIP("192.0.2.8", "udp", 80, actionDirect, "")
	checkIP("2001:db8::8", "udp", 8081, actionDirect, "")
	checkIP("192.0.2.8", "tcp", 80, actionProxy, "primary")
	checkIP("192.0.2.8", "udp", 8082, actionProxy, "primary")
	checkIP("198.51.100.8", "tcp", 443, actionDirect, "")
	checkIP("198.51.100.8", "udp", 443, actionProxy, "primary")
	checkIP("198.51.100.8", "tcp", 444, actionProxy, "primary")

	// Domain AND IP conditions cannot be satisfied by a single target kind
	// without sniffing/resolution; later rules still match.
	e2 := mustNew(t, baseTextConfig(strings.Join([]string{
		"MATCH,{\"domains\":[\"full:and.example\"],\"cidrs\":[\"192.0.2.0/24\"],\"port\":\"443\"},DIRECT",
		"DOMAIN-SUFFIX,and.example,REJECT",
		"IP-CIDR,192.0.2.0/24,primary",
		"FINAL,primary",
	}, "\n"), ""))
	if d := e2.matchDomainConn("and.example", "tcp", 443); d.kind != actionReject {
		t.Fatalf("domain+ip rule should not match a domain target: %+v", d)
	}
	if d := e2.matchIPConn(mustAddr(t, "192.0.2.9"), "tcp", 443); d.kind != actionProxy {
		t.Fatalf("domain+ip rule should not match an IP target: %+v", d)
	}
	if !strings.Contains(e2.NativePlan(), "any 192.0.2.0/24 reject\n") {
		t.Fatalf("compound rule should be a Go handoff in NativePlan: %s", e2.NativePlan())
	}
}

func TestConditionalIPRulesAreNativePlanHandoffs(t *testing.T) {
	rules := strings.Join([]string{
		`{"cidr":"192.0.2.0/24","port":"443","outbound":"direct"}`,
		`{"cidr":"198.51.100.0/24","outbound":"direct"}`,
		`{"cidr":"203.0.113.0/24","network":"udp","outbound":"direct"}`,
		`{"cidr":"10.0.0.0/8","outbound":"reject"}`,
	}, ",")
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, rules))
	want := "direct-v1 1500 reject\n" +
		"any 198.18.0.0/15 reject\n" +
		"any fd00:198:18::/96 reject\n" +
		"any 192.0.2.0/24 reject\n" +
		"any 198.51.100.0/24 direct\n" +
		"any 203.0.113.0/24 reject\n" +
		"any 10.0.0.0/8 reject\n"
	if got := e.NativePlan(); got != want {
		t.Fatalf("NativePlan mismatch:\ngot:\n%s\nwant:\n%s", got, want)
	}
	// The conditional direct rule still works in the full Go engine.
	if d := e.matchIPConn(mustAddr(t, "192.0.2.9"), "tcp", 443); d.kind != actionDirect {
		t.Fatalf("conditional direct rule not matched: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "192.0.2.9"), "tcp", 80); d.kind != actionProxy {
		t.Fatalf("conditional direct rule matched wrong port: %+v", d)
	}
}

func TestGenericRulesForceNativePlanHandoffOnlyAfterTheirOrder(t *testing.T) {
	rules := strings.Join([]string{
		`{"cidr":"192.0.2.0/24","outbound":"direct"}`,
		`{"port":"443","network":"udp","outbound":"reject"}`,
		`{"cidr":"198.51.100.0/24","outbound":"direct"}`,
	}, ",")
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, rules))
	want := "direct-v1 1500 reject\n" +
		"any 198.18.0.0/15 reject\n" +
		"any fd00:198:18::/96 reject\n" +
		"any 192.0.2.0/24 direct\n" +
		"any 198.51.100.0/24 reject\n"
	if got := e.NativePlan(); got != want {
		t.Fatalf("NativePlan mismatch:\ngot:\n%s\nwant:\n%s", got, want)
	}
	// The generic rule is before the second CIDR, so Go rejects UDP/443 for it.
	if d := e.matchIPConn(mustAddr(t, "192.0.2.9"), "udp", 443); d.kind != actionDirect {
		t.Fatalf("earlier direct CIDR should still win: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "198.51.100.9"), "udp", 443); d.kind != actionReject {
		t.Fatalf("generic reject should win for later CIDR: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "198.51.100.9"), "tcp", 443); d.kind != actionDirect {
		t.Fatalf("later direct CIDR should win on TCP: %+v", d)
	}
}

func TestConditionConfigRejectsInvalidAndUnknownFields(t *testing.T) {
	cases := map[string]string{
		"port empty":        basicConfig("192.0.2.53:53", 60, `{"port":"","outbound":"direct"}`),
		"port type":         basicConfig("192.0.2.53:53", 60, `{"port":443,"outbound":"direct"}`),
		"port invalid":      basicConfig("192.0.2.53:53", 60, `{"port":"1-","outbound":"direct"}`),
		"port reverse":      basicConfig("192.0.2.53:53", 60, `{"port":"443-80","outbound":"direct"}`),
		"port overflow":     basicConfig("192.0.2.53:53", 60, `{"port":"65536","outbound":"direct"}`),
		"network empty":     basicConfig("192.0.2.53:53", 60, `{"network":"","outbound":"direct"}`),
		"network invalid":   basicConfig("192.0.2.53:53", 60, `{"network":"icmp","outbound":"direct"}`),
		"network any":       basicConfig("192.0.2.53:53", 60, `{"network":"any","outbound":"direct"}`),
		"network type":      basicConfig("192.0.2.53:53", 60, `{"network":1,"outbound":"direct"}`),
		"domain+suffix":     basicConfig("192.0.2.53:53", 60, `{"domain":"a.example","suffix":"example","outbound":"direct"}`),
		"no condition":      basicConfig("192.0.2.53:53", 60, `{"outbound":"direct"}`),
		"text bad port":     baseTextConfig("DOMAIN,a.example,DIRECT,port=bad\nFINAL,primary\n", ""),
		"text bad net":      baseTextConfig("DOMAIN,a.example,DIRECT,network=icmp\nFINAL,primary\n", ""),
		"text dup modifier": baseTextConfig("DOMAIN,a.example,DIRECT,port=443,port=80\nFINAL,primary\n", ""),
		"match unknown":     baseTextConfig(`MATCH,{"secret":"SECRETVAL","port":"443"},DIRECT`+"\nFINAL,primary\n", ""),
		"match no cond":     baseTextConfig("MATCH,{},DIRECT\nFINAL,primary\n", ""),
		"match bad json":    baseTextConfig("MATCH,{\"port\":},DIRECT\nFINAL,primary\n", ""),
		"match empty cidr":  baseTextConfig(`MATCH,{"cidrs":[]},DIRECT`+"\nFINAL,primary\n", ""),
		"match bad regex":   baseTextConfig(`MATCH,{"domains":["regexp:sekr1t**"]},DIRECT`+"\nFINAL,primary\n", ""),
		"match bad policy":  baseTextConfig(`MATCH,{"port":"443"},missing`+"\nFINAL,primary\n", ""),
		"match in set":      baseTextConfig("RULE-SET,s,DIRECT\nFINAL,primary\n", `"ruleSets":{"s":"MATCH,{\"port\":\"443\"},DIRECT"}`),
	}
	for name, input := range cases {
		t.Run(name, func(t *testing.T) {
			_, err := New(input)
			if err == nil {
				t.Fatalf("expected error for %s", name)
			}
			if strings.Contains(err.Error(), "SECRETVAL") || strings.Contains(err.Error(), "sekr1t") {
				t.Fatalf("error leaked input: %v", err)
			}
		})
	}
}

func TestServePortAndNetworkConditionsTCPAndUDP(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("secondary")
	ruleText := strings.Join([]string{
		`{"domain":"route.example","port":"443","network":"tcp","outbound":"secondary"}`,
		`{"suffix":"route.example","outbound":"primary"}`,
		`{"port":"65531","network":"udp","outbound":"reject"}`,
	}, ",")
	var dl captureDialer
	e := mustNewWithDialer(t, testConfigJSON(1500, "192.0.2.53:53", 60, outbounds, ruleText, "primary"), dl.dial)

	check := func(network, target string, wantOutbound string, wantReject bool) {
		t.Helper()
		local, peer := socketPairOrPipe(t, network)
		err := e.Serve(context.Background(), network, target, local)
		_ = peer.Close()
		calls := dl.callsCopy()
		if wantReject {
			if err == nil {
				t.Fatalf("%s %s should be rejected", network, target)
			}
			if len(calls) != 0 {
				t.Fatalf("rejected target caused dial: %+v", calls)
			}
			return
		}
		if err == nil {
			t.Fatalf("%s %s expected synthetic dial error", network, target)
		}
		if len(calls) != 1 || calls[0].outbound != wantOutbound || calls[0].network != network || calls[0].target != target {
			t.Fatalf("%s %s calls = %+v, want outbound %s", network, target, calls, wantOutbound)
		}
		dl.mu.Lock()
		dl.calls = nil
		dl.mu.Unlock()
	}

	check("tcp", "route.example:443", "secondary", false)
	check("tcp", "route.example:8443", "primary", false)
	check("udp", "route.example:443", "primary", false)
	check("udp", "other.example:65531", "", true)
}

func socketPairOrPipe(t *testing.T, network string) (net.Conn, net.Conn) {
	t.Helper()
	if network == "tcp" {
		return socketPair(t, syscall.SOCK_STREAM)
	}
	return socketPair(t, syscall.SOCK_DGRAM)
}
