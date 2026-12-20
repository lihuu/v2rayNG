package route

import (
	"net/netip"
	"strings"
)

func (e *Engine) matchDomain(name string) destination {
	for _, r := range e.domainRules {
		if r.suffix {
			if name == r.value || strings.HasSuffix(name, "."+r.value) {
				return r.dest
			}
		} else if name == r.value {
			return r.dest
		}
	}
	return e.defaultDest
}

func (e *Engine) matchIP(addr netip.Addr) destination {
	if addr.Is4In6() {
		addr = addr.Unmap()
	}
	for _, r := range e.ipRules {
		if r.prefix.Contains(addr) {
			return r.dest
		}
	}
	return e.defaultDest
}
