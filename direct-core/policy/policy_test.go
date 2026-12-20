package policy

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestCompileValid(t *testing.T) {
	tests := []struct {
		name  string
		input string
		want  string
	}{
		{
			name:  "spec example",
			input: `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct"}],"default":"reject"}`,
			want:  "direct-v1 1500 reject\ntcp 192.0.2.0/24 direct\n",
		},
		{
			name:  "empty rules",
			input: `{"version":1,"mtu":1280,"rules":[],"default":"reject"}`,
			want:  "direct-v1 1280 reject\n",
		},
		{
			name:  "empty rules default direct and max mtu",
			input: `{"version":1,"mtu":9000,"rules":[],"default":"direct"}`,
			want:  "direct-v1 9000 direct\n",
		},
		{
			name:  "order preserved and duplicate rules preserved",
			input: `{"version":1,"mtu":1500,"rules":[{"cidr":"203.0.113.0/24","network":"udp","action":"reject"},{"cidr":"192.0.2.0/24","network":"any","action":"direct"},{"cidr":"192.0.2.0/24","network":"any","action":"direct"},{"cidr":"198.51.100.0/24","network":"tcp","action":"reject"}],"default":"direct"}`,
			want: "direct-v1 1500 direct\n" +
				"udp 203.0.113.0/24 reject\n" +
				"any 192.0.2.0/24 direct\n" +
				"any 192.0.2.0/24 direct\n" +
				"tcp 198.51.100.0/24 reject\n",
		},
		{
			name:  "IPv6 and IPv4 rules",
			input: `{"version":1,"mtu":1500,"rules":[{"cidr":"2001:db8::/32","network":"tcp","action":"direct"},{"cidr":"2001:db8:1::/48","network":"udp","action":"reject"},{"cidr":"::/0","network":"any","action":"reject"},{"cidr":"0.0.0.0/0","network":"tcp","action":"direct"},{"cidr":"198.51.100.7/32","network":"udp","action":"direct"}],"default":"reject"}`,
			want: "direct-v1 1500 reject\n" +
				"tcp 2001:db8::/32 direct\n" +
				"udp 2001:db8:1::/48 reject\n" +
				"any ::/0 reject\n" +
				"tcp 0.0.0.0/0 direct\n" +
				"udp 198.51.100.7/32 direct\n",
		},
		{
			name:  "JSON whitespace and field order accepted",
			input: " \n\t{\n \"default\" : \"reject\" ,\n \"rules\" : [ { \"action\" : \"direct\" , \"network\" : \"any\" , \"cidr\" : \"192.0.2.0/24\" } ] ,\n \"mtu\" : 1500 ,\n \"version\" : 1\n}\r\n ",
			want:  "direct-v1 1500 reject\nany 192.0.2.0/24 direct\n",
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got, err := Compile(tt.input)
			if err != nil {
				t.Fatalf("Compile() unexpected error: %v", err)
			}
			if got != tt.want {
				t.Fatalf("Compile()\n got: %q\nwant: %q", got, tt.want)
			}
			checkOutputShape(t, got)
		})
	}
}

func TestCompileValidMaxRules(t *testing.T) {
	var rules []string
	for i := 0; i < MaxRules; i++ {
		rules = append(rules, fmt.Sprintf(`{"cidr":"192.0.2.%d/32","network":"any","action":"direct"}`, i))
	}
	input := `{"version":1,"mtu":1500,"rules":[` + strings.Join(rules, ",") + `],"default":"reject"}`
	out, err := Compile(input)
	if err != nil {
		t.Fatalf("Compile() unexpected error: %v", err)
	}
	if got := strings.Count(out, "\n"); got != MaxRules+1 {
		t.Fatalf("line count = %d, want %d", got, MaxRules+1)
	}
	checkOutputShape(t, out)
}

func TestCompileInvalidJSON(t *testing.T) {
	tests := []struct {
		name  string
		input string
	}{
		{"empty", ""},
		{"whitespace only", " \t\r\n"},
		{"null root", "null"},
		{"array root", "[]"},
		{"string root", `"x"`},
		{"number root", "1"},
		{"bool root", "true"},
		{"empty object", "{}"},
		{"missing version", `{"mtu":1500,"rules":[],"default":"reject"}`},
		{"missing mtu", `{"version":1,"rules":[],"default":"reject"}`},
		{"missing rules", `{"version":1,"mtu":1500,"default":"reject"}`},
		{"missing default", `{"version":1,"mtu":1500,"rules":[]}`},
		{"version null", `{"version":null,"mtu":1500,"rules":[],"default":"reject"}`},
		{"mtu null", `{"version":1,"mtu":null,"rules":[],"default":"reject"}`},
		{"rules null", `{"version":1,"mtu":1500,"rules":null,"default":"reject"}`},
		{"default null", `{"version":1,"mtu":1500,"rules":[],"default":null}`},
		{"rule null", `{"version":1,"mtu":1500,"rules":[null],"default":"reject"}`},
		{"rule cidr null", `{"version":1,"mtu":1500,"rules":[{"cidr":null,"network":"tcp","action":"direct"}],"default":"reject"}`},
		{"rule network null", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":null,"action":"direct"}],"default":"reject"}`},
		{"rule action null", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":null}],"default":"reject"}`},
		{"version string", `{"version":"1","mtu":1500,"rules":[],"default":"reject"}`},
		{"version zero", `{"version":0,"mtu":1500,"rules":[],"default":"reject"}`},
		{"version two", `{"version":2,"mtu":1500,"rules":[],"default":"reject"}`},
		{"version negative", `{"version":-1,"mtu":1500,"rules":[],"default":"reject"}`},
		{"version float", `{"version":1.0,"mtu":1500,"rules":[],"default":"reject"}`},
		{"version exponent", `{"version":1e0,"mtu":1500,"rules":[],"default":"reject"}`},
		{"version bool", `{"version":true,"mtu":1500,"rules":[],"default":"reject"}`},
		{"mtu below min", `{"version":1,"mtu":1279,"rules":[],"default":"reject"}`},
		{"mtu above max", `{"version":1,"mtu":9001,"rules":[],"default":"reject"}`},
		{"mtu zero", `{"version":1,"mtu":0,"rules":[],"default":"reject"}`},
		{"mtu negative", `{"version":1,"mtu":-1280,"rules":[],"default":"reject"}`},
		{"mtu float", `{"version":1,"mtu":1500.0,"rules":[],"default":"reject"}`},
		{"mtu exponent", `{"version":1,"mtu":1500e0,"rules":[],"default":"reject"}`},
		{"mtu string", `{"version":1,"mtu":"1500","rules":[],"default":"reject"}`},
		{"mtu bool", `{"version":1,"mtu":true,"rules":[],"default":"reject"}`},
		{"rules object", `{"version":1,"mtu":1500,"rules":{},"default":"reject"}`},
		{"rules string", `{"version":1,"mtu":1500,"rules":"[]","default":"reject"}`},
		{"rules bool", `{"version":1,"mtu":1500,"rules":true,"default":"reject"}`},
		{"rule array", `{"version":1,"mtu":1500,"rules":[[]],"default":"reject"}`},
		{"rule string", `{"version":1,"mtu":1500,"rules":["x"],"default":"reject"}`},
		{"rule missing cidr", `{"version":1,"mtu":1500,"rules":[{"network":"tcp","action":"direct"}],"default":"reject"}`},
		{"rule missing network", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","action":"direct"}],"default":"reject"}`},
		{"rule missing action", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp"}],"default":"reject"}`},
		{"rule cidr number", `{"version":1,"mtu":1500,"rules":[{"cidr":1,"network":"tcp","action":"direct"}],"default":"reject"}`},
		{"rule network bool", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":true,"action":"direct"}],"default":"reject"}`},
		{"rule action array", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":[]}],"default":"reject"}`},
		{"default empty", `{"version":1,"mtu":1500,"rules":[],"default":""}`},
		{"default numeric", `{"version":1,"mtu":1500,"rules":[],"default":1}`},
		{"default bool", `{"version":1,"mtu":1500,"rules":[],"default":false}`},
		{"too many rules", maxRulesInput(MaxRules + 1)},
		{"trailing object", `{"version":1,"mtu":1500,"rules":[],"default":"reject"}{}`},
		{"trailing number", `{"version":1,"mtu":1500,"rules":[],"default":"reject"} 0`},
		{"trailing garbage", `{"version":1,"mtu":1500,"rules":[],"default":"reject"} x`},
		{"leading garbage", `x {"version":1,"mtu":1500,"rules":[],"default":"reject"}`},
		{"trailing comma root", `{"version":1,"mtu":1500,"rules":[],"default":"reject",}`},
		{"trailing comma rules", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct"},],"default":"reject"}`},
		{"trailing comma rule", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct",}],"default":"reject"}`},
		{"missing comma", `{"version":1 "mtu":1500,"rules":[],"default":"reject"}`},
		{"missing colon", `{"version" 1,"mtu":1500,"rules":[],"default":"reject"}`},
		{"unclosed root", `{"version":1,"mtu":1500,"rules":[],"default":"reject"`},
		{"invalid UTF-8", "{\"version\":1,\"mtu\":1500,\"rules\":[],\"default\":\"reject\"}\xff"},
		{"UTF-8 BOM", "\xef\xbb\xbf{\"version\":1,\"mtu\":1500,\"rules\":[],\"default\":\"reject\"}"},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got, err := Compile(tt.input)
			if err == nil {
				t.Fatalf("Compile() unexpectedly succeeded: %q", got)
			}
			if got != "" {
				t.Fatalf("Compile() returned output on error: %q", got)
			}
		})
	}
}

func TestCompileCaseSensitive(t *testing.T) {
	tests := []struct {
		name  string
		input string
	}{
		{"version key", `{"Version":1,"mtu":1500,"rules":[],"default":"reject"}`},
		{"mtu key", `{"version":1,"MTU":1500,"rules":[],"default":"reject"}`},
		{"rules key", `{"version":1,"mtu":1500,"Rules":[],"default":"reject"}`},
		{"default key", `{"version":1,"mtu":1500,"rules":[],"Default":"reject"}`},
		{"rule cidr key", `{"version":1,"mtu":1500,"rules":[{"CIDR":"192.0.2.0/24","network":"tcp","action":"direct"}],"default":"reject"}`},
		{"rule network key", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","Network":"tcp","action":"direct"}],"default":"reject"}`},
		{"rule action key", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","Action":"direct"}],"default":"reject"}`},
		{"default value", `{"version":1,"mtu":1500,"rules":[],"default":"Reject"}`},
		{"default value upper", `{"version":1,"mtu":1500,"rules":[],"default":"REJECT"}`},
		{"network value upper", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"TCP","action":"direct"}],"default":"reject"}`},
		{"network value mixed", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"Any","action":"direct"}],"default":"reject"}`},
		{"action value upper", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"DIRECT"}],"default":"reject"}`},
		{"action value mixed", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"Reject"}],"default":"reject"}`},
		{"ipv6 uppercase", `{"version":1,"mtu":1500,"rules":[{"cidr":"2001:DB8::/32","network":"tcp","action":"direct"}],"default":"reject"}`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got, err := Compile(tt.input); err == nil {
				t.Fatalf("Compile() unexpectedly succeeded: %q", got)
			}
		})
	}
}

func TestCompileDuplicateKeys(t *testing.T) {
	tests := []struct {
		name  string
		input string
	}{
		{"version", `{"version":1,"version":1,"mtu":1500,"rules":[],"default":"reject"}`},
		{"mtu", `{"version":1,"mtu":1500,"mtu":1500,"rules":[],"default":"reject"}`},
		{"rules", `{"version":1,"mtu":1500,"rules":[],"rules":[],"default":"reject"}`},
		{"default", `{"version":1,"mtu":1500,"rules":[],"default":"reject","default":"reject"}`},
		{"rule cidr", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","cidr":"192.0.2.0/24","network":"tcp","action":"direct"}],"default":"reject"}`},
		{"rule network", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","network":"udp","action":"direct"}],"default":"reject"}`},
		{"rule action", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct","action":"reject"}],"default":"reject"}`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got, err := Compile(tt.input); err == nil {
				t.Fatalf("Compile() unexpectedly succeeded: %q", got)
			}
		})
	}
}

func TestCompileUnknownFields(t *testing.T) {
	tests := []struct {
		name  string
		input string
	}{
		{"top-level", `{"version":1,"mtu":1500,"rules":[],"default":"reject","extra":1}`},
		{"top-level secret", `{"version":1,"mtu":1500,"rules":[],"default":"reject","secret":"DO_NOT_ECHO_THIS_TOKEN"}`},
		{"rule", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"direct","extra":true}],"default":"reject"}`},
		{"rule proxy action", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"proxy"}],"default":"reject"}`},
		{"rule socks action", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"tcp","action":"socks5"}],"default":"reject"}`},
		{"rule icmp network", `{"version":1,"mtu":1500,"rules":[{"cidr":"192.0.2.0/24","network":"icmp","action":"direct"}],"default":"reject"}`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got, err := Compile(tt.input)
			if err == nil {
				t.Fatalf("Compile() unexpectedly succeeded: %q", got)
			}
			if tt.name == "top-level secret" && strings.Contains(err.Error(), "DO_NOT_ECHO_THIS_TOKEN") {
				t.Fatalf("error echoed input secret: %v", err)
			}
		})
	}
}

func TestCompileCanonicalCIDR(t *testing.T) {
	invalid := []string{
		"",
		"192.0.2.0",
		"192.0.2.0/",
		"192.0.2.0/024",
		"192.0.2.0/33",
		"192.0.2.1/24",
		"192.0.2.1/32/24",
		"192.0.2/24",
		"192.0.2.0/255.255.255.0",
		"192.0.2.0/24 ",
		" 192.0.2.0/24",
		"2001:0DB8::/32",
		"2001:0db8:0:0:0:0:0:0/32",
		"2001:db8::1/32",
		"2001:db8::/129",
		"2001:db8::/032",
		"::ffff:192.0.2.0/120",
		"fe80::%eth0/10",
		"localhost/8",
		"example.com/24",
		"192.0.2.0/-1",
	}
	for _, cidr := range invalid {
		t.Run(cidr, func(t *testing.T) {
			input := fmt.Sprintf(`{"version":1,"mtu":1500,"rules":[{"cidr":%q,"network":"any","action":"direct"}],"default":"reject"}`, cidr)
			if got, err := Compile(input); err == nil {
				t.Fatalf("Compile() accepted non-canonical CIDR %q: %q", cidr, got)
			}
		})
	}

	valid := []string{
		"0.0.0.0/0",
		"192.0.2.0/24",
		"192.0.2.1/32",
		"198.51.100.0/24",
		"203.0.113.0/24",
		"::/0",
		"2001:db8::/32",
		"2001:db8:1::/48",
		"2001:db8::1/128",
	}
	for _, cidr := range valid {
		t.Run("valid_"+cidr, func(t *testing.T) {
			input := fmt.Sprintf(`{"version":1,"mtu":1500,"rules":[{"cidr":%q,"network":"any","action":"direct"}],"default":"reject"}`, cidr)
			want := "direct-v1 1500 reject\nany " + cidr + " direct\n"
			got, err := Compile(input)
			if err != nil {
				t.Fatalf("Compile() rejected canonical CIDR %q: %v", cidr, err)
			}
			if got != want {
				t.Fatalf("got %q, want %q", got, want)
			}
		})
	}
}

func TestCompileErrorDoesNotEchoDefaultSecret(t *testing.T) {
	secret := "DO_NOT_ECHO_THIS_TOKEN"
	input := `{"version":1,"mtu":1500,"rules":[],"default":"` + secret + `"}`
	_, err := Compile(input)
	if err == nil {
		t.Fatal("Compile() unexpectedly succeeded")
	}
	if strings.Contains(err.Error(), secret) {
		t.Fatalf("error echoed input: %v", err)
	}
}

func TestCompileExamples(t *testing.T) {
	paths, err := filepath.Glob(filepath.Join("examples", "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	if len(paths) == 0 {
		t.Fatal("no example files found")
	}
	for _, path := range paths {
		data, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		out, err := Compile(string(data))
		if err != nil {
			t.Fatalf("%s: %v", path, err)
		}
		checkOutputShape(t, out)
	}
}

func maxRulesInput(n int) string {
	var rules []string
	for i := 0; i < n; i++ {
		rules = append(rules, fmt.Sprintf(`{"cidr":"192.0.2.%d/32","network":"any","action":"direct"}`, i%256))
	}
	return `{"version":1,"mtu":1500,"rules":[` + strings.Join(rules, ",") + `],"default":"reject"}`
}

func checkOutputShape(t *testing.T, out string) {
	t.Helper()
	if out == "" {
		t.Fatal("output is empty")
	}
	if !strings.HasSuffix(out, "\n") {
		t.Fatalf("output does not end with LF: %q", out)
	}
	if !strings.HasPrefix(out, "direct-v1 ") {
		t.Fatalf("output missing header: %q", out)
	}
	if strings.Contains(out, "\r") {
		t.Fatalf("output contains CR: %q", out)
	}
	for i, line := range strings.Split(strings.TrimSuffix(out, "\n"), "\n") {
		if line == "" {
			t.Fatalf("line %d is empty: %q", i+1, out)
		}
		for _, r := range line {
			if r > 0x7e || r < 0x20 {
				t.Fatalf("line %d contains non-ASCII: %q", i+1, line)
			}
		}
		if strings.Contains(line, "  ") {
			t.Fatalf("line %d contains repeated space: %q", i+1, line)
		}
		if strings.HasPrefix(line, " ") || strings.HasSuffix(line, " ") {
			t.Fatalf("line %d has leading/trailing space: %q", i+1, line)
		}
	}
}
