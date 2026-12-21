package route

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestDNSConditionalExceptionsReturnFakeIPAndUnconditionalRejectRefuses(t *testing.T) {
	mock := startDNSMock(t, answerA([4]byte{127, 0, 0, 1}, 60))
	ruleText := strings.Join([]string{
		"DOMAIN,tcp443.example,DIRECT,port=443,network=tcp",
		"DOMAIN,tcp443.example,REJECT",
		"DOMAIN,udp443.example,primary,port=443,network=udp",
		"DOMAIN,udp443.example,REJECT",
		"DOMAIN,tcp80.example,DIRECT,port=80,network=tcp",
		"DOMAIN,tcp80.example,REJECT",
		"DOMAIN,allreject.example,REJECT,port=443,network=tcp",
		"DOMAIN,allreject.example,REJECT",
		"DOMAIN,deny.example,REJECT",
		"DOMAIN,reverse.example,REJECT",
		"DOMAIN,reverse.example,DIRECT,port=443,network=tcp",
		"FINAL,primary",
	}, "\n")
	outbounds := testOutbound("primary")
	e := mustNew(t, textConfigWithOutbounds(outbounds, ruleText, ""))

	getA := func(name string) dnsmessage.Message {
		t.Helper()
		raw, err := e.handleDNSQuery(buildDNSQuery(t, 0x4001, name+".", dnsmessage.TypeA))
		if err != nil {
			t.Fatalf("handleDNSQuery(%s): %v", name, err)
		}
		return unpackDNS(t, raw)
	}
	for _, name := range []string{"tcp443.example", "udp443.example", "tcp80.example"} {
		msg := getA(name)
		if msg.RCode != dnsmessage.RCodeSuccess || len(msg.Answers) != 1 {
			t.Fatalf("conditional domain %s should get FakeIP, got %+v", name, msg)
		}
		a, ok := msg.Answers[0].Body.(*dnsmessage.AResource)
		if !ok {
			t.Fatalf("%s: expected A answer", name)
		}
		addr := netip.AddrFrom4(a.A)
		if !fakeV4Prefix.Contains(addr) {
			t.Fatalf("%s: answer %v is outside fake pool", name, addr)
		}
		slot, ok := fakeSlotFromAddr(addr)
		if !ok {
			t.Fatal("fake slot missing")
		}
		domain, ok := e.fake.lookupSlot(slot)
		if !ok || domain != name {
			t.Fatalf("fake reverse = %q/%v, want %q", domain, ok, name)
		}
	}
	for _, name := range []string{"allreject.example", "deny.example", "reverse.example"} {
		msg := getA(name)
		if msg.RCode != dnsmessage.RCodeRefused || len(msg.Answers) != 0 {
			t.Fatalf("%s should be refused, got %+v", name, msg)
		}
	}
	if mock.queries.Load() != 0 {
		t.Fatalf("DNS interception leaked %d upstream queries", mock.queries.Load())
	}

	checkDomain := func(name, network string, port int, kind actionKind, proxy string) {
		t.Helper()
		d := e.matchDomainConn(name, network, port)
		if d.kind != kind || (kind == actionProxy && d.proxy.Name != proxy) {
			t.Fatalf("%s %s/%d -> %+v, want kind=%v proxy=%q", name, network, port, d, kind, proxy)
		}
	}
	checkDomain("tcp443.example", "tcp", 443, actionDirect, "")
	checkDomain("tcp443.example", "tcp", 80, actionReject, "")
	checkDomain("tcp443.example", "udp", 443, actionReject, "")
	checkDomain("udp443.example", "udp", 443, actionProxy, "primary")
	checkDomain("udp443.example", "tcp", 443, actionReject, "")
	checkDomain("tcp80.example", "tcp", 80, actionDirect, "")
	checkDomain("tcp80.example", "tcp", 443, actionReject, "")
	checkDomain("reverse.example", "tcp", 443, actionReject, "")
	checkDomain("allreject.example", "udp", 80, actionReject, "")
}

func TestRuleSetMetadataStatsSourcesAndStrictRejections(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("中文节点")
	groups := `"groups":{"🚀代理":"中文节点"}`
	remoteBody := strings.Join([]string{
		"# comment",
		"[Rule]",
		"DOMAIN-SUFFIX,meta.example,SomeRemotePolicy",
		"DOMAIN-SUFFIX,meta.example,SomeRemotePolicy",
		"DOMAIN-SUFFIX,meta.example,OtherRemotePolicy",
		"DOMAIN,port.example,Remote,port=443,network=tcp",
		"DOMAIN,port.example,Remote,port=80,network=tcp",
		"10.20.0.0/16,Remote",
	}, "\n") + "\n"
	sets := `"ruleSets":{` +
		`"remoteSet":` + quotedJSON(remoteBody) + `,` +
		`"https://rules.example/set.txt?token=TOPSECRET":` + quotedJSON("DOMAIN,https.example,DIRECT\n") + `,` +
		`"geosite:cat":` + quotedJSON("# c\ncat.example\n") + `,` +
		`"geoip:cn":` + quotedJSON("1.2.3.0/24\n") + `,` +
		`"unused-broken":` + quotedJSON("# only comment\nFINAL,DIRECT\n") +
		`}`
	ruleText := strings.Join([]string{
		"# 🚀 中文注释\r\n",
		"RULE-SET,remoteSet,🚀代理\r\n",
		"RULE-SET,https://rules.example/set.txt?token=TOPSECRET,REJECT\r\n",
		"GEOSITE,cat,DIRECT\r\n",
		"GEOIP,CN,REJECT\r\n",
		"DOMAIN,top.example,primary\r\n",
		"FINAL,primary\r\n",
	}, "")
	input := textConfigWithOutbounds(outbounds, ruleText, sets+","+groups)
	e := mustNew(t, input)

	if d := e.matchDomainConn("sub.meta.example", "tcp", 443); d.kind != actionProxy || d.proxy.Name != "中文节点" {
		t.Fatalf("remote metadata altered outer policy: %+v", d)
	}
	if d := e.matchDomainConn("port.example", "tcp", 443); d.kind != actionProxy || d.proxy.Name != "中文节点" {
		t.Fatalf("conditional set entry 443 failed: %+v", d)
	}
	if d := e.matchDomainConn("port.example", "tcp", 80); d.kind != actionProxy || d.proxy.Name != "中文节点" {
		t.Fatalf("conditional set entry 80 failed: %+v", d)
	}
	if d := e.matchIPConn(mustAddr(t, "10.20.1.2"), "tcp", 443); d.kind != actionProxy || d.proxy.Name != "中文节点" {
		t.Fatalf("cidr set entry failed: %+v", d)
	}
	if d := e.matchDomain("https.example"); d.kind != actionReject {
		t.Fatalf("https snapshot key entry failed: %+v", d)
	}
	if d := e.matchDomain("cat.example"); d.kind != actionDirect {
		t.Fatalf("geosite text set entry failed: %+v", d)
	}
	if d := e.matchIP(mustAddr(t, "1.2.3.4")); d.kind != actionReject {
		t.Fatalf("geoip text set entry failed: %+v", d)
	}

	pre, err := Preflight(input)
	if err != nil {
		t.Fatalf("Preflight: %v", err)
	}
	if pre.Status != PreflightStatusReady || !pre.ConfigReady || pre.PendingResolution {
		t.Fatalf("unexpected preflight status: %+v", pre)
	}
	st := pre.RuleSets["remoteSet"]
	if st.Valid != 5 || st.Duplicate != 1 || st.Ignored != 2 || st.Errors != 0 {
		t.Fatalf("remoteSet stats = %+v, want valid=5 duplicate=1 ignored=2 errors=0", st)
	}
	if _, ok := pre.RuleSets["unused-broken"]; ok {
		t.Fatalf("unreferenced broken set should not be compiled or reported: %+v", pre.RuleSets)
	}
	if pre.RuleText.Ignored != 1 || pre.RuleText.Errors != 0 || pre.FinalLine != 7 {
		t.Fatalf("ruleText stats/final = %+v final=%d", pre.RuleText, pre.FinalLine)
	}

	ex, err := e.Explain("sub.meta.example", "tcp", 443)
	if err != nil {
		t.Fatalf("Explain set entry: %v", err)
	}
	if ex.ExpectedAction != "proxy" || ex.PolicyAlias != "🚀代理" || ex.SourceID != "remoteSet" ||
		ex.TopLine != 2 || ex.SetLine != 3 || !ex.Matched || ex.Version != Version {
		t.Fatalf("unexpected set Explain: %+v", ex)
	}
	if ex.OutboundID == "" || strings.Contains(ex.OutboundID, "中文节点") || strings.Contains(ex.OutboundID, testUUID) {
		t.Fatalf("outbound id is not redacted/stable: %q", ex.OutboundID)
	}
	exTop, err := e.Explain("top.example", "tcp", 443)
	if err != nil || exTop.SourceID != "ruleText" || exTop.TopLine != 6 || exTop.SetLine != 0 || exTop.PolicyAlias != "primary" {
		t.Fatalf("unexpected top-level Explain: %+v err=%v", exTop, err)
	}
	exURL, err := e.Explain("https.example", "tcp", 443)
	if err != nil || exURL.SourceID != "https://rules.example/set.txt" {
		t.Fatalf("URL source id not sanitized: %+v err=%v", exURL, err)
	}
	exFinal, err := e.Explain("unmatched.example", "tcp", 443)
	if err != nil || exFinal.Matched || exFinal.SourceID != "ruleText" || exFinal.TopLine != 7 || exFinal.PolicyAlias != "primary" {
		t.Fatalf("unexpected FINAL Explain: %+v err=%v", exFinal, err)
	}

	// Regex quantifier/escaped/grouped commas are unambiguous; top-level comma without a safe policy column is not.
	regexInput := baseTextConfig(strings.Join([]string{
		"RULE-SET,re,DIRECT",
		"FINAL,primary",
	}, "\n"), `"ruleSets":{"re":`+quotedJSON(strings.Join([]string{
		`DOMAIN-REGEX,^a{1,3}y\.example$,REMOTE`,
		`DOMAIN-REGEX,^b\,c\.example$,REMOTE`,
		`DOMAIN-REGEX,^x(,|)y\.example$,REMOTE`,
	}, "\n"))+`}`)
	re := mustNew(t, regexInput)
	for _, name := range []string{"ay.example", "aay.example", "xy.example"} {
		if d := re.matchDomain(name); d.kind != actionDirect {
			t.Fatalf("regex %s did not match: %+v", name, d)
		}
	}
	for _, bad := range []string{
		`DOMAIN-REGEX,^foo,bar$`,
		`DOMAIN-REGEX,^foo,bar$,REMOTE`,
	} {
		badInput := baseTextConfig("RULE-SET,re,DIRECT\nFINAL,primary\n", `"ruleSets":{"re":`+quotedJSON(bad)+`}`)
		if _, err := New(badInput); err == nil || !strings.Contains(err.Error(), "line 1") {
			t.Fatalf("ambiguous regex %q should fail with line, got %v", bad, err)
		}
	}

	// Strict rejection with source ID and set line; no content/token leak.
	badCases := []struct {
		name     string
		key      string
		body     string
		wantLine int
	}{
		{"remote final", "bad", "# c\nFINAL,whatever", 2},
		{"comment only", "empty", "# only\n; comments", 2},
		{"recursive", "rec", "RULE-SET,other,DIRECT", 1},
		{"bad line", "https://rules.example/bad.txt?token=TOPSECRET", "DOMAIN,ok.example\nbroken line", 2},
	}
	for _, tc := range badCases {
		t.Run(tc.name, func(t *testing.T) {
			input := baseTextConfig("RULE-SET,"+tc.key+",DIRECT\nFINAL,primary\n",
				`"ruleSets":{`+quotedJSON(tc.key)+`:`+quotedJSON(tc.body)+`}`)
			raw := PreflightJSON(input)
			var resp struct {
				OK       bool       `json:"ok"`
				Status   string     `json:"status"`
				Error    string     `json:"error"`
				SourceID string     `json:"sourceId"`
				TopLine  int        `json:"topLine"`
				SetLine  int        `json:"setLine"`
				Stats    *RuleStats `json:"stats"`
			}
			if err := json.Unmarshal([]byte(raw), &resp); err != nil {
				t.Fatalf("PreflightJSON invalid JSON: %v raw=%s", err, raw)
			}
			if resp.OK || resp.Status != PreflightStatusError || resp.Error == "" {
				t.Fatalf("expected structured error: %s", raw)
			}
			if resp.TopLine != 1 || resp.SetLine != tc.wantLine {
				t.Fatalf("source lines = top=%d set=%d, want top=1 set=%d raw=%s",
					resp.TopLine, resp.SetLine, tc.wantLine, raw)
			}
			if strings.Contains(raw, "whatever") || strings.Contains(raw, "TOPSECRET") || strings.Contains(raw, "broken line") {
				t.Fatalf("error leaked rule content or token: %s", raw)
			}
			if resp.Stats == nil || resp.Stats.Errors != 1 {
				t.Fatalf("error stats missing: %s", raw)
			}
			if !strings.Contains(resp.SourceID, "bad") && tc.name != "comment only" &&
				!strings.Contains(resp.SourceID, "rules.example") && !strings.Contains(resp.SourceID, "rec") {
				t.Fatalf("unexpected sourceId %q", resp.SourceID)
			}
			if tc.name == "bad line" && strings.Contains(resp.SourceID, "TOPSECRET") {
				t.Fatalf("sourceId leaked token: %q", resp.SourceID)
			}
		})
	}
	unknownTop := baseTextConfig("DOMAIN,a.example,missing\nFINAL,primary\n", "")
	if _, err := New(unknownTop); err == nil || !strings.Contains(err.Error(), "line 1") {
		t.Fatalf("unknown top-level policy must fail, got %v", err)
	}
	if _, err := New(baseTextConfig("RULE-SET,unused-broken,DIRECT\nFINAL,primary\n",
		`"ruleSets":{"unused-broken":"# only comment\nFINAL,DIRECT"}`)); err == nil {
		t.Fatal("referenced comment-only/broken set must fail")
	}
}

func TestPreflightPendingResolutionAndActivationBoundary(t *testing.T) {
	readyInput := baseTextConfig("DOMAIN,a.example,DIRECT\nFINAL,primary\n", "")
	pre, err := Preflight(readyInput)
	if err != nil || pre.Status != PreflightStatusReady || !pre.ConfigReady || pre.PendingResolution {
		t.Fatalf("ready preflight = %+v err=%v", pre, err)
	}
	if len(pre.PendingOutboundIDs) != 0 {
		t.Fatalf("ready preflight has pending ids: %+v", pre.PendingOutboundIDs)
	}

	pendingInput := strings.Replace(readyInput, `"server":"192.0.2.5"`, `"server":"node.example"`, 1)
	if _, err := New(pendingInput); err == nil {
		t.Fatal("activation New must still reject unresolved domain server")
	}
	pending, err := Preflight(pendingInput)
	if err != nil || pending.Status != PreflightStatusPending || pending.ConfigReady || !pending.PendingResolution {
		t.Fatalf("pending preflight = %+v err=%v", pending, err)
	}
	if len(pending.PendingOutboundIDs) != 1 || !strings.HasPrefix(pending.PendingOutboundIDs[0], "outbound-") ||
		strings.Contains(pending.PendingOutboundIDs[0], "node.example") {
		t.Fatalf("pending ids not redacted: %+v", pending.PendingOutboundIDs)
	}
	ex, err := Explain(pendingInput, "a.example", "tcp", 443)
	if err != nil || ex.ExpectedAction != "direct" || !ex.PendingResolution {
		t.Fatalf("pending Explain = %+v err=%v", ex, err)
	}

	// Invalid credentials are never bypassed by pending node resolution.
	badCreds := strings.Replace(pendingInput, testUUID, "not-a-uuid", 1)
	if _, err := Preflight(badCreds); err == nil {
		t.Fatal("pending preflight must still reject invalid credentials")
	}
	if raw := PreflightJSON(badCreds); !strings.Contains(raw, `"ok":false`) || strings.Contains(raw, "not-a-uuid") {
		t.Fatalf("invalid credential preflight response leaked or accepted: %s", raw)
	}
	if _, err := Explain(badCreds, "a.example", "tcp", 443); err == nil {
		t.Fatal("pending Explain must still reject invalid credentials")
	}
	badRule := strings.Replace(pendingInput, "DOMAIN,a.example,DIRECT", "DOMAIN,a.example,missing", 1)
	if raw := PreflightJSON(badRule); !strings.Contains(raw, `"ok":false`) ||
		!strings.Contains(raw, `"topLine":1`) || !strings.Contains(raw, `"sourceId":"ruleText"`) {
		t.Fatalf("rule preflight error missing source: %s", raw)
	}
}

func TestLegacyJSONPreflightExplainAndSharedDecision(t *testing.T) {
	rules := strings.Join([]string{
		`{"domain":"legacy.example","port":"443","network":"tcp","outbound":"direct"}`,
		`{"suffix":"legacy.example","outbound":"reject"}`,
		`{"cidr":"192.0.2.0/24","outbound":"primary"}`,
	}, ",")
	input := testConfigJSON(1500, "192.0.2.53:53", 60,
		testOutbound("primary"), rules, "primary")
	pre, err := Preflight(input)
	if err != nil || pre.Status != PreflightStatusReady || pre.Version != Version {
		t.Fatalf("legacy preflight = %+v err=%v", pre, err)
	}
	ex, err := Explain(input, "legacy.example", "tcp", 443)
	if err != nil || ex.ExpectedAction != "direct" || ex.PolicyAlias != "DIRECT" ||
		ex.SourceID != "rules[0]" || !ex.Matched {
		t.Fatalf("legacy Explain 443 = %+v err=%v", ex, err)
	}
	ex80, err := Explain(input, "legacy.example", "tcp", 80)
	if err != nil || ex80.ExpectedAction != "reject" || ex80.SourceID != "rules[1]" {
		t.Fatalf("legacy Explain 80 = %+v err=%v", ex80, err)
	}
	exDefault, err := Explain(input, "other.example", "udp", 53)
	if err != nil || exDefault.ExpectedAction != "proxy" || exDefault.Matched ||
		exDefault.SourceID != "default" || exDefault.PolicyAlias != "primary" {
		t.Fatalf("legacy default Explain = %+v err=%v", exDefault, err)
	}
	exIP, err := Explain(input, "192.0.2.9", "tcp", 443)
	if err != nil || exIP.ExpectedAction != "proxy" || exIP.SourceID != "rules[2]" {
		t.Fatalf("legacy IP Explain = %+v err=%v", exIP, err)
	}
	pendingLegacy := strings.Replace(input, `"server":"192.0.2.5"`, `"server":"node.example"`, 1)
	if prePending, err := Preflight(pendingLegacy); err != nil || !prePending.PendingResolution {
		t.Fatalf("legacy pending preflight = %+v err=%v", prePending, err)
	}
}

func TestExplainMatchesServeForSyntheticFakeTargetAndReject(t *testing.T) {
	ruleText := strings.Join([]string{
		"DOMAIN-SUFFIX,cond.example,DIRECT,port=443,network=tcp",
		"DOMAIN-SUFFIX,cond.example,REJECT",
		"DOMAIN-SUFFIX,proxy.example,primary",
		"DOMAIN-SUFFIX,deny.example,REJECT",
		"FINAL,primary",
	}, "\n")
	var dialer captureDialer
	e := mustNewWithDialer(t, baseTextConfig(ruleText, ""), dialer.dial)

	// Allocate FakeIPs and verify Serve and Explain share the same winner.
	for _, tc := range []struct {
		name    string
		port    int
		action  string
		alias   string
		topLine int
	}{
		{"cond.example", 443, "direct", "DIRECT", 1},
		{"cond.example", 80, "reject", "REJECT", 2},
		{"proxy.example", 443, "proxy", "primary", 3},
	} {
		raw, err := e.handleDNSQuery(buildDNSQuery(t, 7, tc.name+".", dnsmessage.TypeA))
		if err != nil {
			t.Fatal(err)
		}
		msg := unpackDNS(t, raw)
		a := msg.Answers[0].Body.(*dnsmessage.AResource).A
		fakeHost := netip.AddrFrom4(a).String()
		ex, err := e.Explain(fakeHost, "tcp", tc.port)
		if err != nil {
			t.Fatalf("Explain fake %s: %v", tc.name, err)
		}
		if ex.ExpectedAction != tc.action || ex.PolicyAlias != tc.alias ||
			ex.SourceID != "ruleText" || ex.TopLine != tc.topLine || !ex.Matched {
			t.Fatalf("%s/%d Explain = %+v", tc.name, tc.port, ex)
		}
		local, peer := net.Pipe()
		err = e.Serve(context.Background(), "tcp", net.JoinHostPort(fakeHost, strconv.Itoa(tc.port)), local)
		_ = peer.Close()
		switch tc.action {
		case "direct":
			if err == nil {
				t.Fatal("direct connect should fail in synthetic test")
			}
		case "proxy":
			calls := dialer.callsCopy()
			if len(calls) != 1 || calls[0].outbound != "primary" || calls[0].target != "proxy.example:443" {
				t.Fatalf("Serve winner differs from Explain: calls=%+v", calls)
			}
			dialer.mu.Lock()
			dialer.calls = nil
			dialer.mu.Unlock()
		case "reject":
			if !errors.Is(err, errRejected) {
				t.Fatalf("%s/%d Serve err = %v, want rejected", tc.name, tc.port, err)
			}
			if len(dialer.callsCopy()) != 0 {
				t.Fatal("rejected synthetic target dialed outbound")
			}
		}
	}
	// Reject by domain has no dial either and shares Explain's source.
	localDeny, peerDeny := net.Pipe()
	err := e.Serve(context.Background(), "tcp", "deny.example:443", localDeny)
	_ = peerDeny.Close()
	if !errors.Is(err, errRejected) || len(dialer.callsCopy()) != 0 {
		t.Fatalf("deny Serve err=%v dials=%+v", err, dialer.callsCopy())
	}
	exDeny, err := e.Explain("deny.example", "tcp", 443)
	if err != nil || exDeny.ExpectedAction != "reject" || exDeny.PolicyAlias != "REJECT" ||
		exDeny.SourceID != "ruleText" || exDeny.TopLine != 4 || !exDeny.Matched {
		t.Fatalf("deny Explain = %+v err=%v", exDeny, err)
	}

	// Unknown synthetic address is rejected by both without dialing.
	local, peer := net.Pipe()
	err = e.Serve(context.Background(), "tcp", "198.18.200.1:443", local)
	_ = peer.Close()
	if !errors.Is(err, errRejected) {
		t.Fatalf("unknown fake Serve = %v", err)
	}
	ex, err := e.Explain("198.18.200.1", "tcp", 443)
	if err != nil || ex.ExpectedAction != "reject" || ex.SourceID != "fakeip" {
		t.Fatalf("unknown fake Explain = %+v err=%v", ex, err)
	}
	if len(dialer.callsCopy()) != 0 {
		t.Fatal("unknown fake target triggered dial")
	}

	// Conditional TCP/UDP contexts match Explain and live matcher.
	for _, tc := range []struct {
		network string
		port    int
		action  string
	}{
		{"tcp", 443, "direct"},
		{"tcp", 80, "reject"},
		{"udp", 443, "reject"},
	} {
		ex, err := e.Explain("cond.example", tc.network, tc.port)
		if err != nil || ex.ExpectedAction != tc.action {
			t.Fatalf("cond %s/%d Explain = %+v err=%v, want %s", tc.network, tc.port, ex, err, tc.action)
		}
		wantKind := actionDirect
		if tc.action == "reject" {
			wantKind = actionReject
		}
		if got := e.matchDomainConn("cond.example", tc.network, tc.port).kind; got != wantKind {
			t.Fatalf("cond %s/%d match = %v, want %v", tc.network, tc.port, got, wantKind)
		}
	}

	// No active engine/dial/network side effect from standalone preflight/explain.
	if pre, err := Preflight(baseTextConfig(ruleText, "")); err != nil || pre.Status != PreflightStatusReady {
		t.Fatalf("repeated preflight failed: %+v %v", pre, err)
	}
	if len(dialer.callsCopy()) != 0 {
		t.Fatal("preflight/explain caused dials")
	}
}

func TestPreflightJSONUnicodeNewlineAndSizeErrors(t *testing.T) {
	outbounds := testOutbound("primary") + "," + testOutbound("节点")
	ruleText := "\uFEFF# 中文注释 🚀\r\n" +
		"DOMAIN,unicode.example,🚀代理\r\n" +
		"FINAL,primary\r\n"
	groups := `"groups":{"🚀代理":"节点"}`
	input := textConfigWithOutbounds(outbounds, ruleText, groups)
	raw := PreflightJSON(input)
	if !strings.Contains(raw, `"ok":true`) || !strings.Contains(raw, `"status":"ready"`) {
		t.Fatalf("unicode preflight failed: %s", raw)
	}
	var pre struct {
		RuleText RuleStats `json:"ruleText"`
	}
	if err := json.Unmarshal([]byte(raw), &pre); err != nil {
		t.Fatalf("unicode preflight JSON: %v", err)
	}
	if pre.RuleText.Ignored != 1 {
		t.Fatalf("newline/comment stats wrong: %+v raw=%s", pre.RuleText, raw)
	}
	exRaw := ExplainJSON(input, "unicode.example", "tcp", 443)
	var ex struct {
		OK             bool   `json:"ok"`
		ExpectedAction string `json:"expectedAction"`
		PolicyAlias    string `json:"policyAlias"`
		SourceID       string `json:"sourceId"`
		TopLine        int    `json:"topLine"`
	}
	if err := json.Unmarshal([]byte(exRaw), &ex); err != nil {
		t.Fatalf("unicode explain JSON: %v", err)
	}
	if !ex.OK || ex.ExpectedAction != "proxy" || ex.PolicyAlias != "🚀代理" ||
		ex.SourceID != "ruleText" || ex.TopLine != 2 {
		t.Fatalf("unicode explain mismatch: %+v raw=%s", ex, exRaw)
	}
	// Oversized config is rejected as structured error without echoing content.
	big := strings.Repeat(" ", maxTextBytes+1)
	rawBig := PreflightJSON(big)
	if !strings.Contains(rawBig, `"ok":false`) || strings.Contains(rawBig, "     ") {
		t.Fatalf("oversized preflight response wrong: %s", rawBig)
	}
	// Invalid UTF-8 is rejected like activation.
	rawBad := PreflightJSON(string([]byte{'#', 0xff, '\n'}))
	if !strings.Contains(rawBad, `"ok":false`) {
		t.Fatalf("invalid UTF-8 preflight accepted: %s", rawBad)
	}
}

func TestLargeCIDRAndRuleSetPreflightExplain(t *testing.T) {
	var b strings.Builder
	for i := 0; i < 300; i++ {
		action := "DIRECT"
		if i >= 253 {
			action = "REJECT"
		}
		fmt.Fprintf(&b, "IP-CIDR,10.%d.%d.0/24,%s\n", i/256, i%256, action)
	}
	b.WriteString("FINAL,primary\n")
	input := baseTextConfig(b.String(), "")
	e := mustNew(t, input)
	ex, err := e.Explain("10.1.43.9", "udp", 443)
	if err != nil || ex.ExpectedAction != "reject" || !ex.Matched ||
		ex.SourceID != "ruleText" || ex.TopLine != 300 {
		t.Fatalf("beyond-253 Explain = %+v err=%v", ex, err)
	}
	if raw := ExplainJSON(input, "10.1.43.9", "udp", 443); !strings.Contains(raw, `"expectedAction":"reject"`) {
		t.Fatalf("beyond-253 ExplainJSON = %s", raw)
	}

	var domains strings.Builder
	for i := 0; i < 20000; i++ {
		fmt.Fprintf(&domains, "d%d.example\n", i)
	}
	setInput := baseTextConfig("RULE-SET,big,DIRECT\nFINAL,primary\n",
		`"ruleSets":{"big":`+quotedJSON(domains.String())+`}`)
	pre, err := Preflight(setInput)
	if err != nil || pre.RuleSets["big"].Valid != 20000 {
		t.Fatalf("20k preflight = %+v err=%v", pre, err)
	}
	exBig, err := Explain(setInput, "sub.d19999.example", "tcp", 443)
	if err != nil || exBig.ExpectedAction != "direct" || exBig.SourceID != "big" ||
		exBig.TopLine != 1 || exBig.SetLine != 20000 {
		t.Fatalf("20k Explain = %+v err=%v", exBig, err)
	}
}

// Keep imports used by helper types in this file.
var _ = syscall.AF_UNIX
var _ = time.Second
