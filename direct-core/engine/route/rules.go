package route

import (
	"net/netip"
	"sort"
	"strings"
)

func addStringRule(m map[string][]orderedRule, key string, r orderedRule) {
	list := m[key]
	if n := len(list); n > 0 && list[n-1].order > r.order {
		list = append(list, r)
		sort.SliceStable(list, func(i, j int) bool { return list[i].order < list[j].order })
	} else {
		list = append(list, r)
	}
	m[key] = list
}

func addPrefixRule(m map[netip.Prefix][]orderedRule, prefix netip.Prefix, r orderedRule) {
	list := m[prefix]
	if n := len(list); n > 0 && list[n-1].order > r.order {
		list = append(list, r)
		sort.SliceStable(list, func(i, j int) bool { return list[i].order < list[j].order })
	} else {
		list = append(list, r)
	}
	m[prefix] = list
}

// buildIndexes compiles exact and suffix domain rules, CIDR rules and
// port/network-only rules into lookup indexes. Keyword and regexp rules stay
// ordered and are only scanned until an indexed rule proves an earlier match.
func (e *Engine) buildIndexes() {
	e.domainExact = make(map[string][]orderedRule)
	e.domainSuffix = make(map[string][]orderedRule)
	e.domainOther = nil
	e.ipV4 = make(map[netip.Prefix][]orderedRule)
	e.ipV6 = make(map[netip.Prefix][]orderedRule)

	for _, r := range e.domainRules {
		if r.never {
			continue
		}
		or := orderedRule{order: r.order, dest: r.dest, limit: r.limit}
		switch {
		case r.re != nil || r.keyword:
			e.domainOther = append(e.domainOther, r)
		case r.suffix:
			addStringRule(e.domainSuffix, r.value, or)
		default:
			addStringRule(e.domainExact, r.value, or)
		}
	}
	sort.SliceStable(e.domainOther, func(i, j int) bool {
		return e.domainOther[i].order < e.domainOther[j].order
	})
	for _, r := range e.ipRules {
		if r.never {
			continue
		}
		or := orderedRule{order: r.order, dest: r.dest, limit: r.limit}
		if r.prefix.Addr().Is4() {
			addPrefixRule(e.ipV4, r.prefix, or)
		} else {
			addPrefixRule(e.ipV6, r.prefix, or)
		}
	}
	sort.SliceStable(e.genericRules, func(i, j int) bool {
		return e.genericRules[i].order < e.genericRules[j].order
	})
}

func firstListedMatch(list []orderedRule, network string, port, bestOrder int) (orderedRule, bool) {
	for _, r := range list {
		if r.order >= bestOrder {
			break
		}
		if r.limit.matches(network, port) {
			return r, true
		}
	}
	return orderedRule{}, false
}

func (e *Engine) matchDomain(name string) destination {
	return e.matchDomainConn(name, "", 0)
}

func (e *Engine) matchDomainConn(name, network string, port int) destination {
	const noOrder = int(^uint(0) >> 1)
	bestOrder := noOrder
	var best destination
	found := false
	consider := func(order int, dest destination) {
		if order < bestOrder {
			bestOrder = order
			best = dest
			found = true
		}
	}

	for _, r := range e.genericRules {
		if r.order >= bestOrder {
			break
		}
		if r.limit.matches(network, port) {
			consider(r.order, r.dest)
			break
		}
	}
	if list, ok := e.domainExact[name]; ok {
		if r, ok := firstListedMatch(list, network, port, bestOrder); ok {
			consider(r.order, r.dest)
		}
	}
	if len(e.domainSuffix) != 0 {
		for s := name; s != ""; {
			if list, ok := e.domainSuffix[s]; ok {
				if r, ok := firstListedMatch(list, network, port, bestOrder); ok {
					consider(r.order, r.dest)
				}
			}
			i := strings.IndexByte(s, '.')
			if i < 0 {
				break
			}
			s = s[i+1:]
		}
	}
	for _, r := range e.domainOther {
		if r.order >= bestOrder {
			break
		}
		if !r.limit.matches(network, port) {
			continue
		}
		matched := false
		if r.re != nil {
			matched = r.re.MatchString(name)
		} else if r.keyword {
			matched = strings.Contains(name, r.value)
		}
		if matched {
			consider(r.order, r.dest)
			break
		}
	}
	if found {
		return best
	}
	return e.defaultDest
}

func (e *Engine) matchIP(addr netip.Addr) destination {
	return e.matchIPConn(addr, "", 0)
}

func (e *Engine) matchIPConn(addr netip.Addr, network string, port int) destination {
	if addr.Is4In6() {
		addr = addr.Unmap()
	}
	if !addr.IsValid() {
		return e.defaultDest
	}
	const noOrder = int(^uint(0) >> 1)
	bestOrder := noOrder
	var best destination
	found := false
	consider := func(order int, dest destination) {
		if order < bestOrder {
			bestOrder = order
			best = dest
			found = true
		}
	}

	for _, r := range e.genericRules {
		if r.order >= bestOrder {
			break
		}
		if r.limit.matches(network, port) {
			consider(r.order, r.dest)
			break
		}
	}
	if addr.Is4() {
		for bits := 0; bits <= 32; bits++ {
			p := netip.PrefixFrom(addr, bits).Masked()
			if list, ok := e.ipV4[p]; ok {
				if r, ok := firstListedMatch(list, network, port, bestOrder); ok {
					consider(r.order, r.dest)
				}
			}
		}
	} else {
		for bits := 0; bits <= 128; bits++ {
			p := netip.PrefixFrom(addr, bits).Masked()
			if list, ok := e.ipV6[p]; ok {
				if r, ok := firstListedMatch(list, network, port, bestOrder); ok {
					consider(r.order, r.dest)
				}
			}
		}
	}
	if found {
		return best
	}
	return e.defaultDest
}
