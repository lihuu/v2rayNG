package route

import (
	"strings"
	"testing"
)

func TestExplicitChainGraphValidatesAndBindsLanding(t *testing.T) {
	cfg := func(via string) string {
		first := testOutbound("first")
		landing := strings.Replace(testOutbound("landing"), `"name":"landing"`, `"name":"landing","via":"`+via+`"`, 1)
		return textConfigWithOutbounds(first+","+landing, "FINAL,landing", "")
	}
	e, err := New(cfg("first"))
	if err != nil {
		t.Fatalf("valid chain rejected: %v", err)
	}
	defer e.Close()
	d, err := e.decideConnection("tcp", "target.example", 443)
	if err != nil || d.dest.proxy.Name != "landing" {
		t.Fatalf("expected landing, got %+v %v", d, err)
	}
	for _, via := range []string{"missing", "landing", "direct", "reject"} {
		if got, err := New(cfg(via)); err == nil {
			got.Close()
			t.Fatalf("accepted invalid chain %s", via)
		}
	}
	loop := strings.Replace(cfg("first"), `"name":"first"`, `"name":"first","via":"landing"`, 1)
	if got, err := New(loop); err == nil {
		got.Close()
		t.Fatal("accepted cyclic chain")
	}
}

// Imported specific domain sets must win ahead of a broad Google rule, while
// unrelated Google and final traffic stay on the ordinary outbound.
func TestSpecificRuleSetSelectsChainBeforeBroadProxyRule(t *testing.T) {
	first := testOutbound("ordinary")
	landing := strings.Replace(testOutbound("isp"), `"name":"isp"`, `"name":"isp","via":"ordinary"`, 1)
	rules := "MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\n" +
		"RULE-SET,isp-domains,isp\nDOMAIN-SUFFIX,google.com,ordinary\nDOMAIN-SUFFIX,cn,DIRECT\nFINAL,ordinary"
	sets := `"ruleSets":{"isp-domains":"DOMAIN,accounts.google.com,DIRECT\nDOMAIN-SUFFIX,gemini.google.com,DIRECT"}`
	e, err := New(textConfigWithOutbounds(first+","+landing, rules, sets))
	if err != nil {
		t.Fatal(err)
	}
	defer e.Close()
	for _, tc := range []struct {
		domain, network, proxy string
		kind                   actionKind
	}{
		{"accounts.google.com", "tcp", "isp", actionProxy},
		{"gemini.google.com", "tcp", "isp", actionProxy},
		{"sub.gemini.google.com", "tcp", "isp", actionProxy},
		{"www.google.com", "tcp", "ordinary", actionProxy},
		{"abc.accounts.google.com", "tcp", "ordinary", actionProxy},
		{"www.baidu.cn", "tcp", "", actionDirect},
		{"accounts.google.com", "udp", "", actionReject},
	} {
		d, err := e.decideConnection(tc.network, tc.domain, 443)
		if err != nil || d.dest.kind != tc.kind || (tc.proxy != "" && d.dest.proxy.Name != tc.proxy) {
			t.Fatalf("%s/%s: expected %v %s, got %+v %v", tc.domain, tc.network, tc.kind, tc.proxy, d.dest, err)
		}
	}
}
