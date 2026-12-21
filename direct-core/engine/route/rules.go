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
		or := orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source}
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
		or := orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source}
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

func firstListedAnyLimit(list []orderedRule, bestOrder int) (orderedRule, bool) {
	for _, r := range list {
		if r.order >= bestOrder {
			break
		}
		return r, true
	}
	return orderedRule{}, false
}

// matchDecision is the single winner used by both live connection routing and
// Explain. Matched is false when the FINAL/default destination won.
type matchDecision struct {
	dest    destination
	source  ruleSource
	order   int
	matched bool
}

func (e *Engine) fallbackDecision() matchDecision {
	return matchDecision{
		dest:    e.defaultDest,
		source:  e.defaultSource,
		order:   int(^uint(0) >> 1),
		matched: false,
	}
}

func (e *Engine) matchDomain(name string) destination {
	return e.matchDomainConn(name, "", 0)
}

func (e *Engine) matchDomainConn(name, network string, port int) destination {
	return e.matchDomainDecision(name, network, port, false).dest
}

func (e *Engine) matchDomainDecision(name, network string, port int, anyLimit bool) matchDecision {
	const noOrder = int(^uint(0) >> 1)
	bestOrder := noOrder
	best := e.fallbackDecision()
	found := false
	consider := func(r orderedRule) {
		if r.order < bestOrder {
			bestOrder = r.order
			best = matchDecision{dest: r.dest, source: r.source, order: r.order, matched: true}
			found = true
		}
	}
	limitMatches := func(l matchLimit) bool {
		return anyLimit || l.matches(network, port)
	}
	first := func(list []orderedRule) (orderedRule, bool) {
		if anyLimit {
			return firstListedAnyLimit(list, bestOrder)
		}
		return firstListedMatch(list, network, port, bestOrder)
	}

	for _, r := range e.genericRules {
		if r.order >= bestOrder {
			break
		}
		if limitMatches(r.limit) {
			consider(orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source})
			break
		}
	}
	if list, ok := e.domainExact[name]; ok {
		if r, ok := first(list); ok {
			consider(r)
		}
	}
	if len(e.domainSuffix) != 0 {
		for s := name; s != ""; {
			if list, ok := e.domainSuffix[s]; ok {
				if r, ok := first(list); ok {
					consider(r)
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
		if !limitMatches(r.limit) {
			continue
		}
		matched := false
		if r.re != nil {
			matched = r.re.MatchString(name)
		} else if r.keyword {
			matched = strings.Contains(name, r.value)
		}
		if matched {
			consider(orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source})
			break
		}
	}
	if found {
		return best
	}
	return e.fallbackDecision()
}

// dnsUnconditionalDirect permits a real DNS answer only if a connection's
// domain identity is not required to select a different action. An earlier
// domain-specific port/protocol exception still requires FakeIP. Generic
// rejecting restrictions (e.g. UDP/443) can be evaluated from IP traffic
// without the DNS name; generic proxy exceptions cannot be assumed direct.
func (e *Engine) dnsUnconditionalDirect(name string) bool {
	dec := e.matchDomainDecision(name, "", 0, false)
	if dec.dest.kind != actionDirect {
		return false
	}
	for _, r := range e.genericRules {
		if r.order >= dec.order {
			break
		}
		if r.dest.kind == actionProxy {
			return false
		}
	}
	conflict := func(list []orderedRule) bool {
		for _, r := range list {
			if r.order >= dec.order {
				break
			}
			if r.dest.kind != actionDirect {
				return true
			}
		}
		return false
	}
	if conflict(e.domainExact[name]) {
		return false
	}
	for suffix := name; suffix != ""; {
		if conflict(e.domainSuffix[suffix]) {
			return false
		}
		i := strings.IndexByte(suffix, '.')
		if i < 0 {
			break
		}
		suffix = suffix[i+1:]
	}
	for _, r := range e.domainOther {
		if r.order >= dec.order {
			break
		}
		if r.dest.kind == actionDirect {
			continue
		}
		if (r.re != nil && r.re.MatchString(name)) || (r.keyword && strings.Contains(name, r.value)) {
			return false
		}
	}
	return true
}

// matchDomainPotential reports the earliest domain-matching rule regardless of
// its port/network condition. It is used only by conservative DNS rejection so
// an earlier conditional rule cannot be hidden by a later unconditional reject.
func (e *Engine) matchDomainPotential(name string, beforeOrder int) (matchDecision, bool) {
	const noOrder = int(^uint(0) >> 1)
	bestOrder := beforeOrder
	if bestOrder > noOrder {
		bestOrder = noOrder
	}
	var best matchDecision
	found := false
	consider := func(r orderedRule) {
		if r.order < bestOrder {
			bestOrder = r.order
			best = matchDecision{dest: r.dest, source: r.source, order: r.order, matched: true}
			found = true
		}
	}
	for _, r := range e.genericRules {
		if r.order >= bestOrder {
			break
		}
		consider(orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source})
		break
	}
	if list, ok := e.domainExact[name]; ok {
		if r, ok := firstListedAnyLimit(list, bestOrder); ok {
			consider(r)
		}
	}
	if len(e.domainSuffix) != 0 {
		for s := name; s != ""; {
			if list, ok := e.domainSuffix[s]; ok {
				if r, ok := firstListedAnyLimit(list, bestOrder); ok {
					consider(r)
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
		matched := false
		if r.re != nil {
			matched = r.re.MatchString(name)
		} else if r.keyword {
			matched = strings.Contains(name, r.value)
		}
		if matched {
			consider(orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source})
			break
		}
	}
	return best, found
}

func (e *Engine) matchIP(addr netip.Addr) destination {
	return e.matchIPConn(addr, "", 0)
}

func (e *Engine) matchIPConn(addr netip.Addr, network string, port int) destination {
	return e.matchIPDecision(addr, network, port).dest
}

func (e *Engine) matchIPDecision(addr netip.Addr, network string, port int) matchDecision {
	if addr.Is4In6() {
		addr = addr.Unmap()
	}
	if !addr.IsValid() {
		return e.fallbackDecision()
	}
	const noOrder = int(^uint(0) >> 1)
	bestOrder := noOrder
	best := e.fallbackDecision()
	found := false
	consider := func(r orderedRule) {
		if r.order < bestOrder {
			bestOrder = r.order
			best = matchDecision{dest: r.dest, source: r.source, order: r.order, matched: true}
			found = true
		}
	}

	for _, r := range e.genericRules {
		if r.order >= bestOrder {
			break
		}
		if r.limit.matches(network, port) {
			consider(orderedRule{order: r.order, dest: r.dest, limit: r.limit, source: r.source})
			break
		}
	}
	if addr.Is4() {
		for bits := 0; bits <= 32; bits++ {
			p := netip.PrefixFrom(addr, bits).Masked()
			if list, ok := e.ipV4[p]; ok {
				if r, ok := firstListedMatch(list, network, port, bestOrder); ok {
					consider(r)
				}
			}
		}
	} else {
		for bits := 0; bits <= 128; bits++ {
			p := netip.PrefixFrom(addr, bits).Masked()
			if list, ok := e.ipV6[p]; ok {
				if r, ok := firstListedMatch(list, network, port, bestOrder); ok {
					consider(r)
				}
			}
		}
	}
	if found {
		return best
	}
	return e.fallbackDecision()
}
