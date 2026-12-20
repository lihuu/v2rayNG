package route

import (
	"fmt"
	"strings"
	"testing"
)

func TestConfigRejectsInvalidJSONAndFields(t *testing.T) {
	base := basicConfig("192.0.2.53:53", 60, "")
	cases := map[string]string{
		"empty":            "",
		"not object":       `[]`,
		"invalid utf8":     string([]byte{0xff, 0xfe, '{', '}'}),
		"trailing":         base + `{}`,
		"missing version":  strings.Replace(base, `"version":2,`, ``, 1),
		"version 1":        strings.Replace(base, `"version":2`, `"version":1`, 1),
		"version float":    strings.Replace(base, `"version":2`, `"version":2.0`, 1),
		"unknown top":      strings.Replace(base, `"version":2`, `"version":2,"secret":"supersecret"`, 1),
		"duplicate top":    strings.Replace(base, `"version":2`, `"version":2,"version":2`, 1),
		"duplicate nested": strings.Replace(base, `"ttl":60`, `"ttl":60,"ttl":60`, 1),
		"missing mtu":      strings.Replace(base, `"mtu":1500,`, ``, 1),
		"mtu low":          strings.Replace(base, `"mtu":1500`, `"mtu":1279`, 1),
		"mtu high":         strings.Replace(base, `"mtu":1500`, `"mtu":9001`, 1),
		"missing dns":      strings.Replace(base, `"dns":{"upstream":"192.0.2.53:53","ttl":60},`, ``, 1),
		"dns unknown":      strings.Replace(base, `"ttl":60`, `"ttl":60,"extra":1`, 1),
		"dns missing ttl":  strings.Replace(base, `,"ttl":60`, ``, 1),
		"upstream host":    strings.Replace(base, `"192.0.2.53:53"`, `"dns.example:53"`, 1),
		"upstream no port": strings.Replace(base, `"192.0.2.53:53"`, `"192.0.2.53"`, 1),
		"upstream zero":    strings.Replace(base, `"192.0.2.53:53"`, `"192.0.2.53:0"`, 1),
		"ttl zero":         strings.Replace(base, `"ttl":60`, `"ttl":0`, 1),
		"ttl huge":         strings.Replace(base, `"ttl":60`, `"ttl":86401`, 1),
		"no outbounds":     testConfigJSON(1500, "192.0.2.53:53", 60, "", "", "primary"),
		"missing outbounds": strings.Replace(base,
			`"outbounds":[`+testOutbound("primary")+`],`, ``, 1),
		"missing rules":   strings.Replace(base, `,"rules":[]`, ``, 1),
		"missing default": strings.Replace(base, `,"default":"primary"`, ``, 1),
		"default direct":  strings.Replace(base, `"default":"primary"`, `"default":"direct"`, 1),
		"default reject":  strings.Replace(base, `"default":"primary"`, `"default":"reject"`, 1),
		"default unknown": strings.Replace(base, `"default":"primary"`, `"default":"other"`, 1),
		"reserved direct": testConfigJSON(1500, "192.0.2.53:53", 60, testOutbound("direct"), "", "direct"),
		"reserved reject": testConfigJSON(1500, "192.0.2.53:53", 60, testOutbound("REJECT"), "", "REJECT"),
		"duplicate outbound": testConfigJSON(1500, "192.0.2.53:53", 60,
			testOutbound("primary")+","+testOutbound("primary"), "", "primary"),
		"outbound unknown field": testConfigJSON(1500, "192.0.2.53:53", 60,
			`{"name":"primary","server":"192.0.2.5","port":443,"uuid":"`+testUUID+`","serverName":"www.example.org","publicKey":"`+testPublicKey+`","shortId":"`+testShortID+`","fingerprint":"chrome","flow":"","extra":1}`,
			"", "primary"),
		"outbound missing name": testConfigJSON(1500, "192.0.2.53:53", 60,
			`{"server":"192.0.2.5","port":443,"uuid":"`+testUUID+`","serverName":"www.example.org","publicKey":"`+testPublicKey+`"}`,
			"", "primary"),
		"outbound bad port": testConfigJSON(1500, "192.0.2.53:53", 60,
			`{"name":"primary","server":"192.0.2.5","port":70000,"uuid":"`+testUUID+`","serverName":"www.example.org","publicKey":"`+testPublicKey+`"}`,
			"", "primary"),
		"outbound bad server": testConfigJSON(1500, "192.0.2.53:53", 60,
			`{"name":"primary","server":"proxy.example","port":443,"uuid":"`+testUUID+`","serverName":"www.example.org","publicKey":"`+testPublicKey+`"}`,
			"", "primary"),
		"rule no condition":      basicConfig("192.0.2.53:53", 60, `{"outbound":"direct"}`),
		"rule two conditions":    basicConfig("192.0.2.53:53", 60, `{"domain":"a.example","suffix":"example","outbound":"direct"}`),
		"rule empty domain":      basicConfig("192.0.2.53:53", 60, `{"domain":"","outbound":"direct"}`),
		"rule empty suffix":      basicConfig("192.0.2.53:53", 60, `{"suffix":"","outbound":"direct"}`),
		"rule empty cidr":        basicConfig("192.0.2.53:53", 60, `{"cidr":"","outbound":"direct"}`),
		"rule empty outbound":    basicConfig("192.0.2.53:53", 60, `{"domain":"a.example","outbound":""}`),
		"rule unknown outbound":  basicConfig("192.0.2.53:53", 60, `{"domain":"a.example","outbound":"missing"}`),
		"rule unknown field":     basicConfig("192.0.2.53:53", 60, `{"domain":"a.example","outbound":"direct","extra":1}`),
		"rule duplicate key":     basicConfig("192.0.2.53:53", 60, `{"domain":"a.example","domain":"b.example","outbound":"direct"}`),
		"rule domain ip":         basicConfig("192.0.2.53:53", 60, `{"domain":"192.0.2.1","outbound":"direct"}`),
		"rule suffix bad":        basicConfig("192.0.2.53:53", 60, `{"suffix":"bad domain","outbound":"direct"}`),
		"rule cidr noncanonical": basicConfig("192.0.2.53:53", 60, `{"cidr":"192.168.1.1/16","outbound":"direct"}`),
		"rule cidr invalid":      basicConfig("192.0.2.53:53", 60, `{"cidr":"not-a-cidr","outbound":"direct"}`),
	}
	for name, input := range cases {
		t.Run(name, func(t *testing.T) {
			_, err := New(input)
			if err == nil {
				t.Fatalf("expected error for %s", name)
			}
			if strings.Contains(err.Error(), "supersecret") || strings.Contains(err.Error(), testUUID) {
				t.Fatalf("error leaked input: %v", err)
			}
		})
	}
}

func TestConfigRuleCountsAndLimits(t *testing.T) {
	var b strings.Builder
	for i := 0; i < 254; i++ {
		if i > 0 {
			b.WriteByte(',')
		}
		fmt.Fprintf(&b, `{"cidr":"10.%d.%d.0/24","outbound":"reject"}`, i/256, i%256)
	}
	if _, err := New(basicConfig("192.0.2.53:53", 60, b.String())); err == nil {
		t.Fatal("expected error for 254 IP rules")
	}

	b.Reset()
	for i := 0; i < 253; i++ {
		if i > 0 {
			b.WriteByte(',')
		}
		fmt.Fprintf(&b, `{"cidr":"10.%d.%d.0/24","outbound":"direct"}`, i/256, i%256)
	}
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, b.String()))
	lines := strings.Split(strings.TrimSuffix(e.NativePlan(), "\n"), "\n")
	if len(lines) != MaxNativePlanLines {
		t.Fatalf("got %d plan lines, want %d", len(lines), MaxNativePlanLines)
	}
	if len(e.ipRules) != 253 {
		t.Fatalf("got %d ip rules, want 253", len(e.ipRules))
	}

	// Domain rules do not consume native-plan lines; 257 of them are accepted
	// because NativePlan only carries the header, fake pools and IP rules.
	b.Reset()
	for i := 0; i < 257; i++ {
		if i > 0 {
			b.WriteByte(',')
		}
		fmt.Fprintf(&b, `{"domain":"d%d.example","outbound":"direct"}`, i)
	}
	e3 := mustNew(t, basicConfig("192.0.2.53:53", 60, b.String()))
	if len(strings.Split(strings.TrimSuffix(e3.NativePlan(), "\n"), "\n")) != 3 {
		t.Fatalf("domain-only plan should have 3 lines")
	}
}

func TestNativePlanFormatAndOrder(t *testing.T) {
	rules := strings.Join([]string{
		`{"suffix":"example.cn","outbound":"direct"}`,
		`{"cidr":"192.168.0.0/16","outbound":"direct"}`,
		`{"domain":"video.example.cn","outbound":"primary"}`,
		`{"cidr":"10.0.0.0/8","outbound":"primary"}`,
		`{"cidr":"172.16.0.0/12","outbound":"reject"}`,
		`{"domain":"deny.example","outbound":"reject"}`,
	}, ",")
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, rules))
	want := "direct-v1 1500 reject\n" +
		"any 198.18.0.0/15 reject\n" +
		"any fd00:198:18::/96 reject\n" +
		"any 192.168.0.0/16 direct\n" +
		"any 10.0.0.0/8 reject\n" +
		"any 172.16.0.0/12 reject\n"
	if got := e.NativePlan(); got != want {
		t.Fatalf("NativePlan mismatch:\ngot:\n%s\nwant:\n%s", got, want)
	}
	if !strings.HasSuffix(e.NativePlan(), "\n") {
		t.Fatal("NativePlan must end with LF")
	}
}

func TestRuleNormalizationAndMatching(t *testing.T) {
	rules := strings.Join([]string{
		`{"domain":"Exact.Example.","outbound":"direct"}`,
		`{"suffix":"example.cn.","outbound":"reject"}`,
		`{"suffix":"video.example.cn","outbound":"direct"}`,
		`{"cidr":"192.168.0.0/16","outbound":"direct"}`,
		`{"cidr":"10.0.0.0/8","outbound":"reject"}`,
	}, ",")
	e := mustNew(t, basicConfig("192.0.2.53:53", 60, rules))

	checkDomain := func(name string, want actionKind) {
		t.Helper()
		if got := e.matchDomain(name); got.kind != want {
			t.Fatalf("domain %q: got action %v, want %v", name, got.kind, want)
		}
	}
	checkDomain("exact.example", actionDirect)
	checkDomain("sub.exact.example", actionProxy) // domain exact only
	checkDomain("example.cn", actionReject)
	checkDomain("a.example.cn", actionReject)
	checkDomain("badexample.cn", actionProxy) // dot boundary
	checkDomain("unmatched.test", actionProxy)

	if d := e.matchIP(mustAddr(t, "192.168.3.4")); d.kind != actionDirect {
		t.Fatalf("cidr direct not matched")
	}
	if d := e.matchIP(mustAddr(t, "10.1.2.3")); d.kind != actionReject {
		t.Fatalf("cidr reject not matched")
	}
	if d := e.matchIP(mustAddr(t, "172.16.0.1")); d.kind != actionProxy {
		t.Fatalf("default proxy not matched")
	}

	// Order matters: exact domain before suffix takes priority.
	rules2 := `{"domain":"video.example.cn","outbound":"primary"},{"suffix":"example.cn","outbound":"direct"}`
	e2 := mustNew(t, basicConfig("192.0.2.53:53", 60, rules2))
	if d := e2.matchDomain("video.example.cn"); d.kind != actionProxy || d.proxy.Name != "primary" {
		t.Fatalf("first rule order not respected: %+v", d)
	}
	if d := e2.matchDomain("other.example.cn"); d.kind != actionDirect {
		t.Fatalf("suffix rule not matched after first rule")
	}
}
