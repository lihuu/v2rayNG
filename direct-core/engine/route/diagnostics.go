package route

import (
	"fmt"
	"strings"
	"sync/atomic"

	"v2raynew/engine/outbound"
)

// diagnosticsEnabled gates the optional aggregate counters. It defaults to
// false so normal mode performs no extra accounting or logging.
var diagnosticsEnabled atomic.Bool

// SetDiagnosticsEnabled toggles privacy-safe aggregate diagnostics.
func SetDiagnosticsEnabled(enabled bool) {
	diagnosticsEnabled.Store(enabled)
}

// DiagnosticsEnabled reports whether aggregate diagnostics are enabled.
func DiagnosticsEnabled() bool {
	return diagnosticsEnabled.Load()
}

var errorCategories = [...]string{
	"config",
	"target",
	"vision443",
	"unsupported",
	"network",
	"tls",
	"vless",
	"timeout",
	"cancelled",
	"other",
}

func errorCategoryIndex(category string) int {
	for i, name := range errorCategories {
		if name == category {
			return i
		}
	}
	if category == "vision_udp443" || category == "unsupported_build" {
		if category == "vision_udp443" {
			return 2
		}
		return 3
	}
	return len(errorCategories) - 1
}

type diagnostics struct {
	serveTCP     atomic.Uint64
	serveUDP     atomic.Uint64
	serveInvalid atomic.Uint64

	routeTCPDirect atomic.Uint64
	routeTCPProxy  atomic.Uint64
	routeTCPReject atomic.Uint64
	routeUDPDirect atomic.Uint64
	routeUDPProxy  atomic.Uint64
	routeUDPReject atomic.Uint64

	proxyTCPDialOK    atomic.Uint64
	proxyTCPDialErr   atomic.Uint64
	proxyTCPRelayOK   atomic.Uint64
	proxyTCPRelayErr  atomic.Uint64
	proxyUDPDialOK    atomic.Uint64
	proxyUDPDialErr   atomic.Uint64
	proxyUDPVision443 atomic.Uint64

	tcpErrs [len(errorCategories)]atomic.Uint64
	udpErrs [len(errorCategories)]atomic.Uint64

	dnsQueriesUDP atomic.Uint64
	dnsQueriesTCP atomic.Uint64
	dnsFakeAnswer atomic.Uint64
	dnsRefused    atomic.Uint64
	dnsEmpty      atomic.Uint64
	dnsFormatErr  atomic.Uint64
	dnsServfail   atomic.Uint64

	dnsUpstreamQueries  atomic.Uint64
	dnsUpstreamErrors   atomic.Uint64
	dnsUpstreamCacheHit atomic.Uint64
}

func (d *diagnostics) incServe(network string) {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	if network == "tcp" {
		d.serveTCP.Add(1)
	} else {
		d.serveUDP.Add(1)
	}
}

func (d *diagnostics) incInvalid() {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	d.serveInvalid.Add(1)
}

func (d *diagnostics) incRoute(network string, kind actionKind) {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	switch network {
	case "tcp":
		switch kind {
		case actionDirect:
			d.routeTCPDirect.Add(1)
		case actionProxy:
			d.routeTCPProxy.Add(1)
		case actionReject:
			d.routeTCPReject.Add(1)
		}
	default:
		switch kind {
		case actionDirect:
			d.routeUDPDirect.Add(1)
		case actionProxy:
			d.routeUDPProxy.Add(1)
		case actionReject:
			d.routeUDPReject.Add(1)
		}
	}
}

func (d *diagnostics) incProxyDialOK(network string) {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	if network == "tcp" {
		d.proxyTCPDialOK.Add(1)
	} else {
		d.proxyUDPDialOK.Add(1)
	}
}

func (d *diagnostics) incProxyDialErr(network string, err error) {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	category := outbound.ClassifyError(err)
	idx := errorCategoryIndex(category)
	if network == "tcp" {
		d.proxyTCPDialErr.Add(1)
		d.tcpErrs[idx].Add(1)
		return
	}
	d.proxyUDPDialErr.Add(1)
	d.udpErrs[idx].Add(1)
	if category == "vision_udp443" {
		d.proxyUDPVision443.Add(1)
	}
}

func (d *diagnostics) incProxyRelay(network string, err error) {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	if network == "tcp" {
		if err == nil {
			d.proxyTCPRelayOK.Add(1)
		} else {
			d.proxyTCPRelayErr.Add(1)
			d.tcpErrs[errorCategoryIndex(outbound.ClassifyError(err))].Add(1)
		}
		return
	}
	if err != nil {
		d.udpErrs[errorCategoryIndex(outbound.ClassifyError(err))].Add(1)
	}
}

func (d *diagnostics) incDNSQuery(network string) {
	if d == nil || !diagnosticsEnabled.Load() {
		return
	}
	if network == "tcp" {
		d.dnsQueriesTCP.Add(1)
	} else {
		d.dnsQueriesUDP.Add(1)
	}
}

func (d *diagnostics) snapshot() string {
	var b strings.Builder
	add := func(key string, value uint64) {
		if b.Len() > 0 {
			b.WriteByte(' ')
		}
		fmt.Fprintf(&b, "%s=%d", key, value)
	}
	add("serve_tcp", d.serveTCP.Load())
	add("serve_udp", d.serveUDP.Load())
	add("serve_invalid", d.serveInvalid.Load())
	add("route_tcp_direct", d.routeTCPDirect.Load())
	add("route_tcp_proxy", d.routeTCPProxy.Load())
	add("route_tcp_reject", d.routeTCPReject.Load())
	add("route_udp_direct", d.routeUDPDirect.Load())
	add("route_udp_proxy", d.routeUDPProxy.Load())
	add("route_udp_reject", d.routeUDPReject.Load())
	add("proxy_tcp_dial_ok", d.proxyTCPDialOK.Load())
	add("proxy_tcp_dial_err", d.proxyTCPDialErr.Load())
	add("proxy_tcp_relay_ok", d.proxyTCPRelayOK.Load())
	add("proxy_tcp_relay_err", d.proxyTCPRelayErr.Load())
	add("proxy_udp_dial_ok", d.proxyUDPDialOK.Load())
	add("proxy_udp_dial_err", d.proxyUDPDialErr.Load())
	add("proxy_udp_vision443_reject", d.proxyUDPVision443.Load())
	for i, name := range errorCategories {
		add("proxy_tcp_err_"+name, d.tcpErrs[i].Load())
		add("proxy_udp_err_"+name, d.udpErrs[i].Load())
	}
	add("dns_queries_udp", d.dnsQueriesUDP.Load())
	add("dns_queries_tcp", d.dnsQueriesTCP.Load())
	add("dns_fake_answer", d.dnsFakeAnswer.Load())
	add("dns_refused", d.dnsRefused.Load())
	add("dns_empty", d.dnsEmpty.Load())
	add("dns_format_error", d.dnsFormatErr.Load())
	add("dns_servfail", d.dnsServfail.Load())
	add("dns_upstream_queries", d.dnsUpstreamQueries.Load())
	add("dns_upstream_errors", d.dnsUpstreamErrors.Load())
	add("dns_upstream_cache_hits", d.dnsUpstreamCacheHit.Load())
	return b.String()
}

// Diagnostics returns the privacy-safe aggregate snapshot for this engine.
func (e *Engine) Diagnostics() string {
	if !DiagnosticsEnabled() || e.diag == nil {
		return ""
	}
	return e.diag.snapshot()
}
