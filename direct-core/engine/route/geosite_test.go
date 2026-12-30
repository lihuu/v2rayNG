package route

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestCanonicalGeoSiteRuleSetSemanticsAndPreflight(t *testing.T) {
	canonicalBytes, err := os.ReadFile(filepath.Join("..", "..", "checks", "fixtures", "geosite-google.rule-set.txt"))
	if err != nil {
		t.Fatalf("read canonical geosite fixture: %v", err)
	}
	canonical := string(canonicalBytes)
	ruleText := strings.Join([]string{
		"GEOSITE,google,AI服务",
		"FINAL,primary",
	}, "\n") + "\n"
	extra := `"groups":{"AI服务":"primary"},"ruleSets":{"geosite:google":` + quotedJSON(canonical) + `}`
	input := textConfigWithOutbounds(testOutbound("primary"), ruleText, extra)
	e := mustNew(t, input)

	cases := []struct {
		host      string
		wantAlias string
		setLine   int
	}{
		{"google.com", "AI服务", 1},
		{"mail.google.com", "AI服务", 1},
		{"notgoogle.com", "primary", 0},
		{"google.com.evil", "primary", 0},
		{"signin.gstatic.com", "AI服务", 2},
		{"sub.signin.gstatic.com", "primary", 0},
		{"youtube.com", "AI服务", 3},
		{"studio.youtube.com", "AI服务", 3},
		{"myadtracker.example", "AI服务", 4},
		{"tracker.example", "primary", 0},
		{"cdn12.example.org", "AI服务", 5},
		{"cdnX.example.org", "primary", 0},
		{"cdn12.example.org.evil", "primary", 0},
		{"cdn12a.example.org", "primary", 0},
	}
	for _, tc := range cases {
		ex, err := e.Explain(tc.host, "tcp", 443)
		if err != nil {
			t.Fatalf("Explain(%s): %v", tc.host, err)
		}
		if ex.ExpectedAction != "proxy" || ex.PolicyAlias != tc.wantAlias {
			t.Fatalf("%s: unexpected policy %+v", tc.host, ex)
		}
		if tc.setLine == 0 {
			if ex.Matched || ex.SourceID != "ruleText" || ex.TopLine != 2 {
				t.Fatalf("%s: expected FINAL miss, got %+v", tc.host, ex)
			}
			continue
		}
		if !ex.Matched || ex.SourceID != "geosite:google" || ex.TopLine != 1 || ex.SetLine != tc.setLine {
			t.Fatalf("%s: expected geosite line %d, got %+v", tc.host, tc.setLine, ex)
		}
		if ex.OutboundID == "" || strings.Contains(ex.OutboundID, testUUID) || strings.Contains(ex.OutboundID, testPublicKey) {
			t.Fatalf("%s: invalid redacted outbound id %q", tc.host, ex.OutboundID)
		}
	}

	pre, err := Preflight(input)
	if err != nil {
		t.Fatalf("Preflight: %v", err)
	}
	if pre.Status != PreflightStatusReady || !pre.ConfigReady || pre.PendingResolution {
		t.Fatalf("unexpected preflight: %+v", pre)
	}
	st := pre.RuleSets["geosite:google"]
	if st.Valid != 5 || st.Duplicate != 0 || st.Errors != 0 {
		t.Fatalf("geosite stats = %+v, want valid=5 duplicate=0 errors=0", st)
	}
}

func TestInvalidCanonicalGeoSiteBodyUsesExistingStrictPreflight(t *testing.T) {
	badBodies := []string{
		"DOMAIN-REGEX,[\n",
		"IP-CIDR,10.0.0.0/8\n",
		"include:google.com\n",
		"DOMAIN,google.com,REMOTE\nFINAL,DIRECT\n",
	}
	for _, body := range badBodies {
		input := textConfigWithOutbounds(
			testOutbound("primary"),
			"GEOSITE,google,DIRECT\nFINAL,primary\n",
			`"ruleSets":{"geosite:google":`+quotedJSON(body)+`}`,
		)
		raw := PreflightJSON(input)
		if !strings.Contains(raw, `"ok":false`) {
			t.Fatalf("invalid geosite body accepted: %q raw=%s", body, raw)
		}
		if strings.Contains(raw, "TOPSECRET") || strings.Contains(body, "TOPSECRET") {
			t.Fatal("unexpected secret in test")
		}
	}

	// Old binary dat-like bytes are never accepted as a text GeoSite rule set.
	binary := string([]byte{0x0a, 0x05, 0x67, 0x6f, 0x6f, 0x67, 0x6c, 0x65})
	input := textConfigWithOutbounds(
		testOutbound("primary"),
		"GEOSITE,google,DIRECT\nFINAL,primary\n",
		`"ruleSets":{"geosite:google":`+quotedJSON(binary)+`}`,
	)
	if _, err := New(input); err == nil {
		t.Fatal("binary dat-like body must not parse as a text GeoSite rule set")
	}
}

func writeRuleSetFile(t *testing.T, dir, name, body string) (string, string) {
	t.Helper()
	path := filepath.Join(dir, name)
	if err := os.WriteFile(path, []byte(body), 0600); err != nil {
		t.Fatalf("write rule set file: %v", err)
	}
	sum := sha256.Sum256([]byte(body))
	return path, hex.EncodeToString(sum[:])
}

func TestGeoSiteAttributedFileBackedRuleSetAndFailClosed(t *testing.T) {
	dir := t.TempDir()
	body := strings.Join([]string{
		"DOMAIN-SUFFIX,google.com",
		"DOMAIN,signin.gstatic.com",
		"DOMAIN-KEYWORD,adtracker",
		"DOMAIN-REGEX,^cdn[0-9]+[.]example[.]org$",
	}, "\n") + "\n"
	path, sha := writeRuleSetFile(t, dir, "google-cn.rules", body)
	ruleText := "GEOSITE,GOOGLE@CN,AI服务\nFINAL,primary\n"
	extra := `"groups":{"AI服务":"primary"},"ruleSetFiles":{"geosite:google@cn":` +
		`{"path":` + quotedJSON(path) + `,"sha256":` + quotedJSON(sha) + `}}`
	input := textConfigWithOutbounds(testOutbound("primary"), ruleText, extra)
	pre, err := Preflight(input)
	if err != nil {
		t.Fatalf("file-backed geosite preflight: %v", err)
	}
	if pre.Status != PreflightStatusReady || !pre.ConfigReady {
		t.Fatalf("file-backed geosite status: %+v", pre)
	}
	if st := pre.RuleSets["geosite:google@cn"]; st.Valid != 4 || st.Errors != 0 {
		t.Fatalf("file-backed geosite stats: %+v", st)
	}
	e := mustNew(t, input)
	for _, tc := range []struct {
		host string
		want bool
	}{
		{"google.com", true},
		{"mail.google.com", true},
		{"signin.gstatic.com", true},
		{"myadtracker.example", true},
		{"cdn42.example.org", true},
		{"notgoogle.com", false},
	} {
		ex, err := e.Explain(tc.host, "tcp", 443)
		if err != nil {
			t.Fatalf("Explain(%s): %v", tc.host, err)
		}
		matched := ex.Matched && ex.SourceID == "geosite:google@cn" && ex.TopLine == 1
		if matched != tc.want {
			t.Fatalf("%s: matched=%v got %+v want %v", tc.host, matched, ex, tc.want)
		}
	}

	// Missing, digest-mismatched, invalid UTF-8, directory and oversized files fail closed.
	badExtras := map[string]string{
		"missing": `"ruleSetFiles":{"geosite:google@cn":{"path":` +
			quotedJSON(filepath.Join(dir, "missing.rules")) + `,"sha256":` + quotedJSON(sha) + `}}`,
		"digest": `"ruleSetFiles":{"geosite:google@cn":{"path":` + quotedJSON(path) +
			`,"sha256":` + quotedJSON(strings.Repeat("0", 64)) + `}}`,
		"duplicate": `"ruleSets":{"geosite:google@cn":"google.com"},"ruleSetFiles":{"geosite:google@cn":` +
			`{"path":` + quotedJSON(path) + `,"sha256":` + quotedJSON(sha) + `}}`,
		"missing sha": `"ruleSetFiles":{"geosite:google@cn":{"path":` + quotedJSON(path) + `}}`,
		"unknown field": `"ruleSetFiles":{"geosite:google@cn":{"path":` + quotedJSON(path) +
			`,"sha256":` + quotedJSON(sha) + `,"extra":1}}`,
	}
	badPath := filepath.Join(dir, "bad-utf8.rules")
	if err := os.WriteFile(badPath, []byte{'D', 0xff, '\n'}, 0600); err != nil {
		t.Fatal(err)
	}
	badSum := sha256.Sum256([]byte{'D', 0xff, '\n'})
	badExtras["utf8"] = `"ruleSetFiles":{"geosite:google@cn":{"path":` + quotedJSON(badPath) +
		`,"sha256":` + quotedJSON(hex.EncodeToString(badSum[:])) + `}}`
	emptyPath, emptySha := writeRuleSetFile(t, dir, "empty.rules", "")
	badExtras["empty"] = `"ruleSetFiles":{"geosite:google@cn":{"path":` + quotedJSON(emptyPath) +
		`,"sha256":` + quotedJSON(emptySha) + `}}`
	dirPath := filepath.Join(dir, "a-directory")
	if err := os.Mkdir(dirPath, 0700); err != nil {
		t.Fatal(err)
	}
	badExtras["directory"] = `"ruleSetFiles":{"geosite:google@cn":{"path":` + quotedJSON(dirPath) +
		`,"sha256":` + quotedJSON(sha) + `}}`
	for name, extra := range badExtras {
		input := textConfigWithOutbounds(testOutbound("primary"), ruleText, extra)
		raw := PreflightJSON(input)
		if !strings.Contains(raw, `"ok":false`) {
			t.Fatalf("%s file-backed set accepted: %s", name, raw)
		}
		if strings.Contains(raw, "google.com") || strings.Contains(raw, "adtracker") {
			t.Fatalf("%s error leaked rule content: %s", name, raw)
		}
	}
	// ruleSetFiles without ruleText is rejected.
	inputNoText := `{"version":2,"mtu":1500,"dns":{"upstream":"192.0.2.53:53","ttl":60},` +
		`"outbounds":[` + testOutbound("primary") + `],"default":"primary","rules":[],` +
		`"ruleSetFiles":{"x":{"path":` + quotedJSON(path) + `,"sha256":` + quotedJSON(sha) + `}}}`
	if _, err := New(inputNoText); err == nil {
		t.Fatal("ruleSetFiles without ruleText accepted")
	}
}

func TestLargeGeoSiteFileBoundDoesNotRaiseOrdinarySetLimit(t *testing.T) {
	dir := t.TempDir()
	var b strings.Builder
	const count = 100001 // current official CN is 108260; file path allows up to 300000.
	for i := 0; i < count; i++ {
		fmt.Fprintf(&b, "DOMAIN-SUFFIX,d%d.example\n", i)
	}
	body := b.String()
	path, sha := writeRuleSetFile(t, dir, "large-geosite.rules", body)
	input := textConfigWithOutbounds(
		testOutbound("primary"),
		"GEOSITE,big,DIRECT\nFINAL,primary\n",
		`"ruleSetFiles":{"geosite:big":{"path":`+quotedJSON(path)+`,"sha256":`+quotedJSON(sha)+`}}`,
	)
	pre, err := Preflight(input)
	if err != nil {
		t.Fatalf("large geosite preflight: %v", err)
	}
	if pre.RuleSets["geosite:big"].Valid != count {
		t.Fatalf("large geosite valid=%d want %d", pre.RuleSets["geosite:big"].Valid, count)
	}
	ex, err := Explain(input, "sub.d100000.example", "tcp", 443)
	if err != nil || ex.ExpectedAction != "direct" || ex.SourceID != "geosite:big" || ex.SetLine != count {
		t.Fatalf("large geosite explain = %+v err=%v", ex, err)
	}
	// Ordinary inline ruleSet still enforces the existing 100000 cap.
	inline := textConfigWithOutbounds(
		testOutbound("primary"),
		"RULE-SET,big,DIRECT\nFINAL,primary\n",
		`"ruleSets":{"big":`+quotedJSON(body)+`}`,
	)
	if raw := PreflightJSON(inline); !strings.Contains(raw, `"ok":false`) {
		t.Fatalf("ordinary 100001-entry set accepted: %s", raw)
	}
}

// A frozen Android path/digest manifest does not authorize changed file bytes.
func TestGeoSiteFileChangedAfterPreflightRejectsActivation(t *testing.T) {
	path, sha := writeRuleSetFile(t, t.TempDir(), "geo.rules", "DOMAIN-SUFFIX,original.example\n")
	input := textConfigWithOutbounds(testOutbound("primary"), "GEOSITE,geo,DIRECT\nFINAL,primary\n",
		`"ruleSetFiles":{"geosite:geo":{"path":`+quotedJSON(path)+`,"sha256":`+quotedJSON(sha)+`}}`)
	if _, err := Preflight(input); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte("DOMAIN-SUFFIX,modified.example\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if e, err := New(input); err == nil {
		e.Close()
		t.Fatal("modified rule file activated")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if e, err := New(input); err == nil {
		e.Close()
		t.Fatal("removed rule file activated")
	}
}
