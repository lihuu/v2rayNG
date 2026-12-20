package bridge

import (
	"fmt"
	"strings"
)

// SetDiagnosticsEnabled toggles optional aggregate diagnostics for this bridge.
// It defaults to false.
func (b *Bridge) SetDiagnosticsEnabled(enabled bool) {
	b.diagEnabled.Store(enabled)
}

// Diagnostics returns privacy-safe aggregate counters for the bridge and the
// active route engine when available.
func (b *Bridge) Diagnostics() string {
	if !b.diagEnabled.Load() {
		return ""
	}
	var sb strings.Builder
	add := func(key string, value uint64) {
		if sb.Len() > 0 {
			sb.WriteByte(' ')
		}
		fmt.Fprintf(&sb, "%s=%d", key, value)
	}
	add("bridge_serve_total", b.serveTotal.Load())
	add("bridge_serve_errors", b.serveErrors.Load())
	add("bridge_serve_panics", b.servePanics.Load())

	b.mu.Lock()
	s := b.active
	b.mu.Unlock()
	if s == nil {
		return sb.String()
	}
	type diagnosticsProvider interface {
		Diagnostics() string
	}
	if provider, ok := s.engine.(diagnosticsProvider); ok {
		if extra := provider.Diagnostics(); extra != "" {
			sb.WriteByte(' ')
			sb.WriteString(extra)
		}
	}
	return sb.String()
}
