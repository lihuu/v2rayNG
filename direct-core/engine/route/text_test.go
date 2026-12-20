package route

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func quotedJSON(s string) string {
	b, err := json.Marshal(s)
	if err != nil {
		panic(err)
	}
	return string(b)
}

func textConfigWithOutbounds(outbounds, ruleText, extra string) string {
	extraPart := ""
	if extra != "" {
		extraPart = "," + extra
	}
	return fmt.Sprintf(`{"version":2,"mtu":1500,"dns":{"upstream":"192.0.2.53:53","ttl":60},"outbounds":[%s],"ruleText":%s%s}`,
		outbounds, quotedJSON(ruleText), extraPart)
}

func baseTextConfig(ruleText, extra string) string {
	return textConfigWithOutbounds(testOutbound("primary"), ruleText, extra)
}

func TestTextConfigValidationAndErrors(t *testing.T) {
	validText := "[Rule]\r\nDOMAIN,exact.example,DIRECT\r\nFINAL,primary\r\n"
	valid := baseTextConfig(validText, "")
	mustNew(t, valid)

	cases := map[string]string{
		"ruleText with rules":       strings.Replace(valid, `"ruleText":`, `"rules":[],"ruleText":`, 1),
		"ruleText with default":     strings.Replace(valid, `"ruleText":`, `"default":"primary","ruleText":`, 1),
		"ruleSets without ruleText": fmt.Sprintf(`{"version":2,"mtu":1500,"dns":{"upstream":"192.0.2.53:53","ttl":60},"outbounds":[%s],"rules":[],"default":"primary","ruleSets":{"a":"x"}}`, testOutbound("primary")),
		"groups without ruleText":   fmt.Sprintf(`{"version":2,"mtu":1500,"dns":{"upstream":"192.0.2.53:53","ttl":60},"outbounds":[%s],"rules":[],"default":"primary","groups":{"g":"primary"}}`, testOutbound("primary")),
		"missing FINAL":             baseTextConfig("DOMAIN,a.example,DIRECT\n", ""),
		"FINAL direct":              baseTextConfig("FINAL,DIRECT\n", ""),
		"FINAL reject":              baseTextConfig("FINAL,reject\n", ""),
		"FINAL unknown":             baseTextConfig("FINAL,missing\n", ""),
		"duplicate FINAL":           baseTextConfig("FINAL,primary\nFINAL,primary\n", ""),
		"rule after FINAL":          baseTextConfig("FINAL,primary\nDOMAIN,a.example,DIRECT\n", ""),
		"unknown rule type":         baseTextConfig("DOMAIN,a.example,DIRECT\nUNKNOWN,foo,DIRECT\nFINAL,primary\n", ""),
		"missing policy":            baseTextConfig("DOMAIN,a.example\nFINAL,primary\n", ""),
		"bad domain":                baseTextConfig("DOMAIN,a.example,DIRECT\nDOMAIN-SUFFIX,bad domain,SECRETVALUE\nFINAL,primary\n", ""),
		"bad regex":                 baseTextConfig("DOMAIN,a.example,DIRECT\nDOMAIN-REGEX,sekr1t**,REJECT\nFINAL,primary\n", ""),
		"bad cidr":                  baseTextConfig("IP-CIDR,10.0.0.1/8,DIRECT\nFINAL,primary\n", ""),
		"v6 in IP-CIDR":             baseTextConfig("IP-CIDR,2001:db8::/32,DIRECT\nFINAL,primary\n", ""),
		"v4 in IP-CIDR6":            baseTextConfig("IP-CIDR6,10.0.0.0/8,DIRECT\nFINAL,primary\n", ""),
		"bad no-resolve":            baseTextConfig("IP-CIDR,10.0.0.0/8,DIRECT,bad\nFINAL,primary\n", ""),
		"unknown section":           baseTextConfig("[Other]\nFINAL,primary\n", ""),
		"unknown outbound":          baseTextConfig("DOMAIN,a.example,missing\nFINAL,primary\n", ""),
		"unknown final group":       baseTextConfig("FINAL,missing\n", ""),
	}
	for name, input := range cases {
		t.Run(name, func(t *testing.T) {
			_, err := New(input)
			if err == nil {
				t.Fatalf("expected error for %s", name)
			}
			if strings.Contains(err.Error(), "SECRETVALUE") || strings.Contains(err.Error(), "sekr1t") {
				t.Fatalf("error leaked input: %v", err)
			}
		})
	}

	_, err := New(baseTextConfig("DOMAIN,a.example,DIRECT\nDOMAIN-SUFFIX,bad domain,SECRETVALUE\nFINAL,primary\n", ""))
	if err == nil || !strings.Contains(err.Error(), "line 2") {
		t.Fatalf("error should contain line number 2, got %v", err)
	}
	_, err = New(baseTextConfig("DOMAIN-REGEX,sekr1t**,REJECT\nFINAL,primary\n", ""))
	if err == nil || !strings.Contains(err.Error(), "line 1") || strings.Contains(err.Error(), "sekr1t") {
		t.Fatalf("regex error should have line and not leak pattern, got %v", err)
	}
}

func TestTextRuleTypesOrderingAndGroups(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("secondary") + "," + testOutbound("中文节点")
	groups := `"groups":{"代理组":"中文节点","grp":"secondary"}`
	ruleText := string([]byte{0xEF, 0xBB, 0xBF}) + strings.Join([]string{
		"# full-line comment",
		"; another comment",
		"  // indented comment",
		"",
		"[filter_local]",
		"domain,Exact.Example.,grp",
		"HOST-SUFFIX,example.cn,DIRECT",
		"domain-keyword,goog,中文节点",
		"DOMAIN-REGEX,^ad[0-9]{1,3}\\.ads\\.test$,REJECT",
		"IP-CIDR,10.0.0.0/8,DIRECT,no-resolve",
		"IP-CIDR6,2001:db8::/32,REJECT",
		"ip6-cidr,fd00::/8,grp",
		"FINAL,代理组",
		"",
	}, "\r\n")
	e := mustNew(t, textConfigWithOutbounds(outbounds, ruleText, groups))

	check := func(name string, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchDomain(name)
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("domain %q -> kind=%v proxy=%q, want kind=%v proxy=%q", name, d.kind, d.proxy.Name, kind, proxy)
		}
	}
	check("exact.example", actionProxy, "secondary")
	check("sub.exact.example", actionProxy, "中文节点")
	check("example.cn", actionDirect, "")
	check("a.example.cn", actionDirect, "")
	check("www.google.com", actionProxy, "中文节点")
	check("ad12.ads.test", actionReject, "")
	check("unmatched.test", actionProxy, "中文节点")

	ipCheck := func(addr string, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchIP(mustAddr(t, addr))
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("ip %q -> kind=%v proxy=%q, want kind=%v proxy=%q", addr, d.kind, d.proxy.Name, kind, proxy)
		}
	}
	ipCheck("10.1.2.3", actionDirect, "")
	ipCheck("2001:db8::1", actionReject, "")
	ipCheck("fd00::1", actionProxy, "secondary")
	ipCheck("8.8.8.8", actionProxy, "中文节点")
	if e.defaultDest.kind != actionProxy || e.defaultDest.proxy.Name != "中文节点" {
		t.Fatalf("unexpected default dest: %+v", e.defaultDest)
	}

	// Earlier suffix rule beats a later exact rule, and vice versa.
	e2 := mustNew(t, baseTextConfig(strings.Join([]string{
		"DOMAIN-SUFFIX,example.com,DIRECT",
		"DOMAIN,a.example.com,REJECT",
		"FINAL,primary",
	}, "\n"), ""))
	if d := e2.matchDomain("a.example.com"); d.kind != actionDirect {
		t.Fatalf("early suffix should win: %+v", d)
	}
	e3 := mustNew(t, baseTextConfig(strings.Join([]string{
		"DOMAIN,a.example.com,REJECT",
		"DOMAIN-SUFFIX,example.com,DIRECT",
		"FINAL,primary",
	}, "\n"), ""))
	if d := e3.matchDomain("a.example.com"); d.kind != actionReject {
		t.Fatalf("early exact should win: %+v", d)
	}
	if d := e3.matchDomain("b.example.com"); d.kind != actionDirect {
		t.Fatalf("late suffix should still match: %+v", d)
	}
	e4 := mustNew(t, baseTextConfig(strings.Join([]string{
		"DOMAIN-KEYWORD,ads,DIRECT",
		"DOMAIN-SUFFIX,ads.test,REJECT",
		"FINAL,primary",
	}, "\n"), ""))
	if d := e4.matchDomain("x.ads.test"); d.kind != actionDirect {
		t.Fatalf("early keyword should win: %+v", d)
	}
	e5 := mustNew(t, baseTextConfig(strings.Join([]string{
		"DOMAIN-SUFFIX,ads.test,REJECT",
		"DOMAIN-KEYWORD,ads,DIRECT",
		"FINAL,primary",
	}, "\n"), ""))
	if d := e5.matchDomain("x.ads.test"); d.kind != actionReject {
		t.Fatalf("early suffix should beat keyword: %+v", d)
	}
}

func TestTextRuleSetsGeoAndOuterPolicy(t *testing.T) {
	ruleSets := `"ruleSets":{` +
		`"ads-set":` + quotedJSON(strings.Join([]string{
		"# comment",
		"DOMAIN-SUFFIX,ads.example,REJECT",
		"DOMAIN,exact.set,REJECT",
		"plain.suffix.test",
		"10.20.0.0/16",
	}, "\r\n")) + `,` +
		`"https://example.invalid/set.txt":"DOMAIN,url.example,DIRECT",` +
		`"geoip:cn":"1.2.3.0/24\n# comment\n5.6.0.0/16\n",` +
		`"geosite:google":"google.com\n# comment\nyoutube.com\n"` +
		`}`
	ruleText := strings.Join([]string{
		"[Rule]",
		"RULE-SET,ads-set,DIRECT",
		"RULE-SET,https://example.invalid/set.txt,REJECT",
		"GEOSITE,google,DIRECT",
		"GEOIP,CN,REJECT",
		"FINAL,primary",
	}, "\n")
	e := mustNew(t, baseTextConfig(ruleText, ruleSets))

	check := func(name string, kind actionKind) {
		t.Helper()
		if d := e.matchDomain(name); d.kind != kind {
			t.Fatalf("domain %q -> %v, want %v", name, d.kind, kind)
		}
	}
	check("sub.ads.example", actionDirect) // outer policy overrides inner REJECT
	check("exact.set", actionDirect)
	check("x.plain.suffix.test", actionDirect)
	check("url.example", actionReject)
	check("www.google.com", actionDirect)
	check("unmatched.test", actionProxy)

	ipCheck := func(addr string, kind actionKind) {
		t.Helper()
		if d := e.matchIP(mustAddr(t, addr)); d.kind != kind {
			t.Fatalf("ip %q -> %v, want %v", addr, d.kind, kind)
		}
	}
	ipCheck("10.20.3.4", actionDirect)
	ipCheck("1.2.3.4", actionReject)
	ipCheck("5.6.3.4", actionReject)
	ipCheck("8.8.8.8", actionProxy)

	// Nested sets, FINAL in sets and wrong geo entry kinds are rejected with line numbers.
	badCases := []struct {
		name     string
		sets     string
		text     string
		contains string
	}{
		{"nested set", `"ruleSets":{"bad":"RULE-SET,other,DIRECT"}`, "RULE-SET,bad,DIRECT\nFINAL,primary\n", "line 1"},
		{"final in set", `"ruleSets":{"bad":"# c\nFINAL,DIRECT"}`, "RULE-SET,bad,DIRECT\nFINAL,primary\n", "line 2"},
		{"geoip domain entry", `"ruleSets":{"geoip:cn":"# c\nexample.com"}`, "GEOIP,CN,DIRECT\nFINAL,primary\n", "line 2"},
		{"geosite cidr entry", `"ruleSets":{"geosite:google":"10.0.0.0/8"}`, "GEOSITE,google,DIRECT\nFINAL,primary\n", "line 1"},
		{"missing set", `"ruleSets":{}`, "RULE-SET,missing,DIRECT\nFINAL,primary\n", "line 1"},
		{"set bad policy", `"ruleSets":{"bad":"DOMAIN,a.example,SEKRET"`, "RULE-SET,bad,DIRECT\nFINAL,primary\n", "line 1"},
	}
	for _, tc := range badCases {
		t.Run(tc.name, func(t *testing.T) {
			sets := tc.sets
			if !strings.HasSuffix(sets, "}") {
				sets += `,"geoip:cn":"1.2.3.0/24","geosite:google":"google.com"}`
			}
			_, err := New(baseTextConfig(tc.text, sets))
			if err == nil {
				t.Fatalf("expected error for %s", tc.name)
			}
			if !strings.Contains(err.Error(), tc.contains) {
				t.Fatalf("error %q missing %q", err.Error(), tc.contains)
			}
			if strings.Contains(err.Error(), "SEKRET") || strings.Contains(err.Error(), "example.com") {
				t.Fatalf("error leaked content: %v", err)
			}
		})
	}
}

func TestTextGroupsValidation(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("Secondary")
	cases := map[string]string{
		"reserved direct":   `"groups":{"DIRECT":"primary"}`,
		"reserved reject":   `"groups":{"Reject":"primary"}`,
		"reserved final":    `"groups":{"final":"primary"}`,
		"outbound clash":    `"groups":{"primary":"primary"}`,
		"outbound clash ci": `"groups":{"primary2":"primary","PRIMARY":"Secondary"}`,
		"nested":            `"groups":{"a":"b","b":"primary"}`,
		"self":              `"groups":{"a":"a"}`,
		"unknown target":    `"groups":{"a":"missing"}`,
		"reserved target":   `"groups":{"a":"direct"}`,
	}
	for name, groups := range cases {
		t.Run(name, func(t *testing.T) {
			if _, err := New(textConfigWithOutbounds(outbounds, "FINAL,primary\n", groups)); err == nil {
				t.Fatalf("expected group error for %s", name)
			}
		})
	}
}

func TestTextLargeRuleSetsAndNativePlanCap(t *testing.T) {
	var domains strings.Builder
	for i := 0; i < 20000; i++ {
		fmt.Fprintf(&domains, "d%d.example\n", i)
	}
	var cidrs strings.Builder
	for i := 0; i < 20000; i++ {
		a := i / 256
		b := i % 256
		fmt.Fprintf(&cidrs, "10.%d.%d.0/24\n", a, b)
	}
	ruleSets := `"ruleSets":{"bigdomains":` + quotedJSON(domains.String()) + `,"bigcidrs":` + quotedJSON(cidrs.String()) + `}`
	e := mustNew(t, baseTextConfig("RULE-SET,bigdomains,DIRECT\nRULE-SET,bigcidrs,DIRECT\nFINAL,primary\n", ruleSets))
	if len(e.domainRules) < 20000 || len(e.ipRules) < 20000 {
		t.Fatalf("large rule sets were not expanded: domains=%d ips=%d", len(e.domainRules), len(e.ipRules))
	}
	if d := e.matchDomain("sub.d19999.example"); d.kind != actionDirect {
		t.Fatalf("large domain set miss: %+v", d)
	}
	if d := e.matchIP(mustAddr(t, "10.77.255.9")); d.kind != actionDirect {
		t.Fatalf("large cidr set miss: %+v", d)
	}
	lines := strings.Split(strings.TrimSuffix(e.NativePlan(), "\n"), "\n")
	if len(lines) != MaxNativePlanLines {
		t.Fatalf("NativePlan lines = %d, want %d", len(lines), MaxNativePlanLines)
	}

	// Only the first 253 CIDRs are in NativePlan; later rules still route in Go.
	var b strings.Builder
	for i := 0; i < 300; i++ {
		action := "DIRECT"
		if i >= 253 {
			action = "REJECT"
		}
		fmt.Fprintf(&b, "IP-CIDR,10.%d.%d.0/24,%s\n", i/256, i%256, action)
	}
	b.WriteString("FINAL,primary\n")
	e2 := mustNew(t, baseTextConfig(b.String(), ""))
	planLines := strings.Split(strings.TrimSuffix(e2.NativePlan(), "\n"), "\n")
	if len(planLines) != MaxNativePlanLines {
		t.Fatalf("capped NativePlan lines = %d, want %d", len(planLines), MaxNativePlanLines)
	}
	if strings.Contains(e2.NativePlan(), "10.0.253.0/24") || strings.Contains(e2.NativePlan(), "10.1.43.0/24") {
		t.Fatalf("NativePlan includes CIDRs beyond 253")
	}
	if d := e2.matchIP(mustAddr(t, "10.0.0.9")); d.kind != actionDirect {
		t.Fatalf("first CIDR routing changed: %+v", d)
	}
	if d := e2.matchIP(mustAddr(t, "10.0.252.9")); d.kind != actionDirect {
		t.Fatalf("253rd CIDR routing changed: %+v", d)
	}
	if d := e2.matchIP(mustAddr(t, "10.0.253.9")); d.kind != actionReject {
		t.Fatalf("254th CIDR did not route in Go: %+v", d)
	}
	if d := e2.matchIP(mustAddr(t, "10.1.43.9")); d.kind != actionReject {
		t.Fatalf("CIDR beyond NativePlan did not route in Go: %+v", d)
	}
}
