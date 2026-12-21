package route

import (
	"encoding/json"
	"fmt"
	"testing"
)

// R01/R03/R04: independent core must preserve LAN and first-match policy after
// recreating the engine with every supported core option combination. This is
// the Go route contract, not proof of Android OS VPN routes or live LAN packets.
func TestRegressionRouteOptionsAndRestart(t *testing.T) {
	ruleText := "MATCH,{\"port\":\"443\",\"network\":\"udp\"},REJECT\n" +
		"IP-CIDR,192.168.2.99/32,REJECT,no-resolve\n" +
		"DOMAIN,domestic.example,DIRECT\n" +
		"DOMAIN,blocked.example,REJECT\n" +
		lanRuleBlockForTest() + "FINAL,primary\n"
	for bits := 0; bits < 16; bits++ {
		t.Run(fmt.Sprintf("options-%04b", bits), func(t *testing.T) {
			var cfg map[string]any
			if err := json.Unmarshal([]byte(baseTextConfig(ruleText, "")), &cfg); err != nil {
				t.Fatal(err)
			}
			cfg["dns"].(map[string]any)["fakeIP"] = bits&1 != 0
			cfg["sniffing"] = bits&2 != 0
			cfg["fragment"] = bits&4 != 0
			cfg["mux"] = bits&8 != 0
			raw, err := json.Marshal(cfg)
			if err != nil {
				t.Fatal(err)
			}
			for cycle := 0; cycle < 2; cycle++ {
				e, err := New(string(raw))
				if err != nil {
					t.Fatalf("cycle %d: %v", cycle, err)
				}
				cases := []struct {
					host, network string
					port          int
					want          actionKind
				}{
					{"192.168.2.13", "tcp", 8080, actionDirect},
					{"192.168.2.13", "udp", 8080, actionDirect},
					{"fd12::2", "tcp", 8080, actionDirect},
					{"fd12::2", "udp", 8080, actionDirect},
					{"192.168.2.99", "tcp", 8080, actionReject},
					{"domestic.example", "tcp", 443, actionDirect},
					{"blocked.example", "tcp", 443, actionReject},
					{"203.0.113.9", "tcp", 443, actionProxy},
					{"203.0.113.9", "udp", 443, actionReject},
				}
				for _, c := range cases {
					d, err := e.decideConnection(c.network, c.host, c.port)
					if err != nil || d.dest.kind != c.want {
						e.Close()
						t.Fatalf("cycle=%d %s %s:%d got %v err=%v want %v",
							cycle, c.network, c.host, c.port, d.dest.kind, err, c.want)
					}
				}
				e.Close()
			}
		})
	}
}
