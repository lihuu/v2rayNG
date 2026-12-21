package route

import (
	"fmt"
	"runtime"
	"strings"
	"testing"
)

// A large GeoSite set must be compiled within a bounded allocation budget and
// preserve the last entry, alias and source position. Before compaction this
// case allocated ~90 MiB constructing duplicate, full-size rule objects.
func TestLargeGeoSiteCompilationMemoryBudget(t *testing.T) {
	const count = 30000
	var b strings.Builder
	for i := 0; i < count; i++ {
		fmt.Fprintf(&b, "DOMAIN-SUFFIX,site-%06d.example.cn\n", i)
	}
	path, hash := writeRuleSetFile(t, t.TempDir(), "cn.rules", b.String())
	input := textConfigWithOutbounds(testOutbound("primary"), "GEOSITE,cn,DIRECT\nFINAL,primary\n", fmt.Sprintf(`"ruleSetFiles":{"geosite:cn":{"path":%s,"sha256":%s}}`, quotedJSON(path), quotedJSON(hash)))
	runtime.GC()
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	e, err := New(input)
	if err != nil {
		t.Fatal(err)
	}
	defer e.Close()
	runtime.ReadMemStats(&after)
	allocated := after.TotalAlloc - before.TotalAlloc
	if allocated > 40<<20 {
		t.Errorf("large set compile allocated %.1f MiB; budget 40 MiB", float64(allocated)/(1<<20))
	}
	decision, err := e.Explain("sub.site-029999.example.cn", "tcp", 443)
	if err != nil || decision.ExpectedAction != "direct" || decision.SetLine != count {
		t.Fatalf("last rule lost: %+v %v", decision, err)
	}
}
