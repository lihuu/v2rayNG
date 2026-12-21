//go:build with_utls

package outbound

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"testing"
	"time"
)

// A separate process loads the C + Go runtime. No test dialer is installed.
// Fresh loopback server keys are passed over stdin only.
func TestTunnelToVision(t *testing.T) {
	runner := os.Getenv("DC_TUNNEL_RUNNER")
	if runner == "" {
		t.Skip("run WITH_ENGINE=1 bash direct-core/checks/check.sh")
	}
	primary := newTestServer(t, "xtls-rprx-vision", nil)
	secondary := newTestServer(t, "xtls-rprx-vision", nil)
	secondary.cfg.Name = "second"
	input, err := json.Marshal([]Config{primary.cfg, secondary.cfg})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "python3", "-Bu", "../../checks/v2flows.py", runner)
	cmd.Stdin = bytes.NewReader(input)
	if b, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("%v: %s", err, b)
	} else {
		t.Logf("%s", b)
	}
	for i := 0; i < 2; i++ {
		for _, item := range []struct {
			s    *testServer
			host string
			port uint16
		}{
			{primary, "fallback.test", 8443},
			{primary, "fallback.test", 443},
			{secondary, "named.test", 8444},
		} {
			select {
			case d := <-item.s.destinations:
				if d.Fqdn != item.host || d.Port != item.port {
					t.Fatalf("wrong endpoint %v", d)
				}
			default:
				t.Fatal("destination not received")
			}
		}
	}
	for _, s := range []*testServer{primary, secondary} {
		select {
		case d := <-s.destinations:
			t.Fatalf("unexpected extra destination %v (UDP/443 must not reach proxy)", d)
		default:
		}
	}
}
