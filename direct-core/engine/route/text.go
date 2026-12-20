package route

import (
	"errors"
	"fmt"
	"net/netip"
	"regexp"
	"sort"
	"strings"

	"v2raynew/engine/outbound"
)

const (
	// MaxTextRules bounds the number of expanded rules accepted in text mode.
	// External rule sets may contain at least twenty thousand entries.
	MaxTextRules = 100000

	maxTextBytes       = 16 << 20
	maxRuleSets        = 256
	maxRuleSetBytes    = 32 << 20
	maxRuleSetRules    = 100000
	maxRuleSetKeyLen   = 1024
	maxRegexRules      = 4096
	maxRegexPatternLen = 4096
	maxGroups          = 1024
	maxPolicyNameLen   = 1024
)

type ruleKind uint8

const (
	ruleKindExact ruleKind = iota + 1
	ruleKindSuffix
	ruleKindKeyword
	ruleKindRegex
	ruleKindCIDR
)

type setRule struct {
	kind   ruleKind
	value  string
	re     *regexp.Regexp
	prefix netip.Prefix
	line   int
	limit  matchLimit
}

type parsedRuleSet struct {
	rules []setRule
}

type textParser struct {
	outbounds  map[string]outbound.Config
	groups     map[string]string
	sets       map[string]*parsedRuleSet
	regexCount int
}

type compiledText struct {
	defaultDest destination
	ruleSink
}

func parseRuleSetsValue(v jValue) (map[string]string, error) {
	if v.kind != jObject {
		return nil, errors.New("route: ruleSets must be an object")
	}
	if len(v.obj) > maxRuleSets {
		return nil, errors.New("route: too many ruleSets")
	}
	out := make(map[string]string, len(v.obj))
	total := 0
	for _, key := range v.objKeys {
		if key == "" || len(key) > maxRuleSetKeyLen {
			return nil, errors.New("route: invalid ruleSets key")
		}
		body, err := expectString(v.obj[key], "ruleSets entry")
		if err != nil {
			return nil, err
		}
		total += len(key) + len(body)
		if total > maxRuleSetBytes {
			return nil, errors.New("route: ruleSets too large")
		}
		out[key] = body
	}
	return out, nil
}

func parseGroupsValue(v jValue) (map[string]string, error) {
	if v.kind != jObject {
		return nil, errors.New("route: groups must be an object")
	}
	if len(v.obj) > maxGroups {
		return nil, errors.New("route: too many groups")
	}
	out := make(map[string]string, len(v.obj))
	for _, key := range v.objKeys {
		target, err := expectString(v.obj[key], "groups entry")
		if err != nil {
			return nil, err
		}
		out[key] = target
	}
	return out, nil
}

func hasControlByte(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < 0x20 || s[i] == 0x7f {
			return true
		}
	}
	return false
}

func validateGroups(raw map[string]string, outbounds map[string]outbound.Config) (map[string]string, error) {
	if len(raw) > maxGroups {
		return nil, errors.New("route: too many groups")
	}
	aliasFold := make(map[string]struct{}, len(raw))
	for alias := range raw {
		aliasFold[strings.ToLower(alias)] = struct{}{}
	}
	outboundFold := make(map[string]struct{}, len(outbounds))
	for name := range outbounds {
		outboundFold[strings.ToLower(name)] = struct{}{}
	}
	keys := make([]string, 0, len(raw))
	for alias := range raw {
		keys = append(keys, alias)
	}
	sort.Strings(keys)

	seenAlias := make(map[string]struct{}, len(raw))
	out := make(map[string]string, len(raw))
	for _, alias := range keys {
		target := raw[alias]
		if alias == "" || len(alias) > maxPolicyNameLen || hasControlByte(alias) {
			return nil, errors.New("route: invalid group alias")
		}
		lowAlias := strings.ToLower(alias)
		if lowAlias == "direct" || lowAlias == "reject" || lowAlias == "final" {
			return nil, errors.New("route: group uses reserved name")
		}
		if _, conflict := outboundFold[lowAlias]; conflict {
			return nil, errors.New("route: group conflicts with outbound name")
		}
		if _, dup := seenAlias[lowAlias]; dup {
			return nil, errors.New("route: conflicting group aliases")
		}
		seenAlias[lowAlias] = struct{}{}

		if target == "" || len(target) > maxPolicyNameLen || hasControlByte(target) {
			return nil, errors.New("route: invalid group target")
		}
		lowTarget := strings.ToLower(target)
		if lowTarget == "direct" || lowTarget == "reject" || lowTarget == "final" {
			return nil, errors.New("route: group target uses reserved name")
		}
		if _, nested := aliasFold[lowTarget]; nested {
			return nil, errors.New("route: nested groups are not allowed")
		}
		if _, ok := outbounds[target]; !ok {
			return nil, errors.New("route: group target names unknown outbound")
		}
		out[alias] = target
	}
	return out, nil
}

func stripBOM(s string) string {
	return strings.TrimPrefix(s, "\uFEFF")
}

func splitRuleLines(text string) []string {
	text = stripBOM(text)
	text = strings.ReplaceAll(text, "\r\n", "\n")
	lines := strings.Split(text, "\n")
	for i := range lines {
		lines[i] = strings.TrimSuffix(lines[i], "\r")
	}
	return lines
}

func isIgnoredRuleLine(s string) bool {
	return s == "" || strings.HasPrefix(s, "#") || strings.HasPrefix(s, ";") || strings.HasPrefix(s, "//")
}

func isRuleSectionHeader(s string) bool {
	lower := strings.ToLower(s)
	return lower == "[rule]" || lower == "[filter_local]"
}

// splitRuleFields splits a rule line on commas outside regexp escapes,
// character classes, quantifier braces and groups. This keeps Go regexp
// quantifiers such as {1,3} and grouped commas within one field.
func splitRuleFields(s string) []string {
	var fields []string
	start := 0
	escaped := false
	inClass, braceDepth, parenDepth := 0, 0, 0
	for i := 0; i < len(s); i++ {
		c := s[i]
		if escaped {
			escaped = false
			continue
		}
		if c == '\\' {
			escaped = true
			continue
		}
		switch c {
		case '[':
			inClass++
		case ']':
			if inClass > 0 {
				inClass--
			}
		case '{':
			braceDepth++
		case '}':
			if braceDepth > 0 {
				braceDepth--
			}
		case '(':
			parenDepth++
		case ')':
			if parenDepth > 0 {
				parenDepth--
			}
		case ',':
			if inClass == 0 && braceDepth == 0 && parenDepth == 0 {
				fields = append(fields, strings.TrimSpace(s[start:i]))
				start = i + 1
			}
		}
	}
	fields = append(fields, strings.TrimSpace(s[start:]))
	return fields
}

// splitRuleModifiers removes trailing port=/network= clauses from a standard
// typed rule line. Comma-separated values are re-joined because the field
// splitter treats every comma as a column separator.
func splitRuleModifiers(fields []string) ([]string, matchLimit, error) {
	idx := -1
	for i := 2; i < len(fields); i++ {
		lower := strings.ToLower(fields[i])
		if strings.HasPrefix(lower, "port=") || strings.HasPrefix(lower, "network=") {
			idx = i
			break
		}
	}
	if idx < 0 {
		return fields, matchLimit{}, nil
	}
	base := fields[:idx]
	values := map[string]string{}
	current := ""
	for _, field := range fields[idx:] {
		key := ""
		val := ""
		hasEq := false
		if eq := strings.IndexByte(field, '='); eq >= 0 {
			key = strings.ToLower(strings.TrimSpace(field[:eq]))
			val = strings.TrimSpace(field[eq+1:])
			hasEq = true
		}
		if hasEq && (key == "port" || key == "network") {
			if _, dup := values[key]; dup {
				return nil, matchLimit{}, errors.New("duplicate rule modifier")
			}
			if val == "" {
				return nil, matchLimit{}, errors.New("invalid rule modifier")
			}
			values[key] = val
			current = key
			continue
		}
		if current == "" || !hasEq && strings.TrimSpace(field) == "" {
			return nil, matchLimit{}, errors.New("invalid rule modifier")
		}
		if hasEq && key != "" {
			return nil, matchLimit{}, errors.New("invalid rule modifier")
		}
		values[current] += "," + strings.TrimSpace(field)
	}
	var limit matchLimit
	if raw, ok := values["port"]; ok {
		ports, err := parsePortList(raw)
		if err != nil {
			return nil, matchLimit{}, errors.New("invalid port condition")
		}
		limit.ports = ports
	}
	if raw, ok := values["network"]; ok {
		mask, err := parseNetworkMask(raw)
		if err != nil {
			return nil, matchLimit{}, errors.New("invalid network condition")
		}
		limit.network = mask
	}
	return base, limit, nil
}

func matchLineRest(s string) (string, bool, error) {
	if len(s) < 5 || !strings.EqualFold(s[:5], "MATCH") {
		return "", false, nil
	}
	rest := strings.TrimSpace(s[5:])
	if !strings.HasPrefix(rest, ",") {
		return "", true, errors.New("invalid MATCH rule")
	}
	rest = strings.TrimSpace(rest[1:])
	if !strings.HasPrefix(rest, "{") {
		return "", true, errors.New("invalid MATCH rule")
	}
	depth := 0
	inString := false
	escaped := false
	end := -1
	for i := 0; i < len(rest); i++ {
		c := rest[i]
		if inString {
			if escaped {
				escaped = false
			} else if c == '\\' {
				escaped = true
			} else if c == '"' {
				inString = false
			}
			continue
		}
		switch c {
		case '"':
			inString = true
		case '{':
			depth++
		case '}':
			depth--
			if depth == 0 {
				end = i
			}
		}
		if end >= 0 {
			break
		}
	}
	if end < 0 {
		return "", true, errors.New("invalid MATCH rule")
	}
	after := strings.TrimSpace(rest[end+1:])
	if !strings.HasPrefix(after, ",") {
		return "", true, errors.New("invalid MATCH rule")
	}
	policy := strings.TrimSpace(after[1:])
	if policy == "" || strings.ContainsAny(policy, ",") || hasControlByte(policy) {
		return "", true, errors.New("invalid MATCH rule")
	}
	return rest[:end+1] + "\x00" + policy, true, nil
}

func (p *textParser) parseMatcherToken(token string) (domainMatcher, error) {
	var dm domainMatcher
	if token == "" || hasControlByte(token) {
		return dm, errors.New("invalid domain matcher")
	}
	colon := strings.IndexByte(token, ':')
	if colon < 0 {
		name, err := normalizeDomain(token)
		if err != nil {
			return dm, errors.New("invalid domain matcher")
		}
		dm.suffix, dm.value = true, name
		return dm, nil
	}
	prefix := strings.ToLower(token[:colon])
	value := token[colon+1:]
	switch prefix {
	case "full":
		name, err := normalizeDomain(value)
		if err != nil {
			return dm, errors.New("invalid domain matcher")
		}
		dm.value = name
	case "domain", "suffix":
		name, err := normalizeDomain(value)
		if err != nil {
			return dm, errors.New("invalid domain matcher")
		}
		dm.suffix, dm.value = true, name
	case "keyword":
		kw, err := normalizeKeyword(value)
		if err != nil {
			return dm, errors.New("invalid domain matcher")
		}
		dm.keyword, dm.value = true, kw
	case "regexp", "regex":
		if value == "" || len(value) > maxRegexPatternLen || p.regexCount >= maxRegexRules {
			return dm, errors.New("invalid domain matcher")
		}
		re, err := regexp.Compile(value)
		if err != nil {
			return dm, errors.New("invalid domain matcher")
		}
		p.regexCount++
		dm.re = re
	default:
		return dm, errors.New("invalid domain matcher")
	}
	return dm, nil
}

func (p *textParser) parseMatchConditions(v jValue) ([]domainMatcher, []netip.Prefix, matchLimit, error) {
	var domains []domainMatcher
	var cidrs []netip.Prefix
	var limit matchLimit
	obj, err := expectObject(v, "MATCH")
	if err != nil {
		return nil, nil, limit, errors.New("invalid MATCH rule")
	}
	if err := checkFields(obj, "domains", "cidrs", "port", "network"); err != nil {
		return nil, nil, limit, errors.New("invalid MATCH rule")
	}
	hasCondition := false
	if dv, ok := obj["domains"]; ok {
		arr, err := expectArray(dv, "MATCH domains")
		if err != nil || len(arr) == 0 {
			return nil, nil, limit, errors.New("invalid MATCH domains")
		}
		for _, item := range arr {
			s, err := expectString(item, "MATCH domain")
			if err != nil {
				return nil, nil, limit, errors.New("invalid MATCH domains")
			}
			dm, err := p.parseMatcherToken(s)
			if err != nil {
				return nil, nil, limit, err
			}
			domains = append(domains, dm)
		}
		hasCondition = true
	}
	if cv, ok := obj["cidrs"]; ok {
		arr, err := expectArray(cv, "MATCH cidrs")
		if err != nil || len(arr) == 0 {
			return nil, nil, limit, errors.New("invalid MATCH cidrs")
		}
		for _, item := range arr {
			s, err := expectString(item, "MATCH cidr")
			if err != nil {
				return nil, nil, limit, errors.New("invalid MATCH cidrs")
			}
			prefix, err := parseCanonicalPrefix(s)
			if err != nil {
				return nil, nil, limit, errors.New("invalid MATCH cidrs")
			}
			cidrs = append(cidrs, prefix)
		}
		hasCondition = true
	}
	if pv, ok := obj["port"]; ok {
		s, err := expectString(pv, "MATCH port")
		if err != nil {
			return nil, nil, limit, errors.New("invalid MATCH port")
		}
		ports, err := parsePortList(s)
		if err != nil {
			return nil, nil, limit, errors.New("invalid MATCH port")
		}
		limit.ports = ports
		hasCondition = true
	}
	if nv, ok := obj["network"]; ok {
		s, err := expectString(nv, "MATCH network")
		if err != nil {
			return nil, nil, limit, errors.New("invalid MATCH network")
		}
		mask, err := parseNetworkMask(s)
		if err != nil {
			return nil, nil, limit, errors.New("invalid MATCH network")
		}
		limit.network = mask
		hasCondition = true
	}
	if !hasCondition {
		return nil, nil, limit, errors.New("invalid MATCH rule")
	}
	return domains, cidrs, limit, nil
}

func normalizeKeyword(s string) (string, error) {
	s = strings.ToLower(strings.TrimSpace(s))
	if s == "" || len(s) > 253 || hasControlByte(s) {
		return "", errors.New("invalid keyword")
	}
	for i := 0; i < len(s); i++ {
		if s[i] == ' ' || s[i] == '\t' {
			return "", errors.New("invalid keyword")
		}
	}
	return s, nil
}

func (p *textParser) resolvePolicy(token string) (destination, error) {
	if token == "" {
		return destination{}, errors.New("unknown policy")
	}
	switch strings.ToLower(token) {
	case "direct":
		return destination{kind: actionDirect}, nil
	case "reject":
		return destination{kind: actionReject}, nil
	}
	if cfg, ok := p.outbounds[token]; ok {
		return destination{kind: actionProxy, proxy: cfg}, nil
	}
	if node, ok := p.groups[token]; ok {
		if cfg, ok := p.outbounds[node]; ok {
			return destination{kind: actionProxy, proxy: cfg}, nil
		}
	}
	return destination{}, errors.New("unknown policy")
}

func (p *textParser) resolveFinalPolicy(token string) (destination, error) {
	switch strings.ToLower(token) {
	case "direct", "reject":
		return destination{}, errors.New("FINAL must name a proxy")
	}
	dest, err := p.resolvePolicy(token)
	if err != nil || dest.kind != actionProxy {
		return destination{}, errors.New("FINAL must name a proxy")
	}
	return dest, nil
}

func (p *textParser) lookupSet(name string) (*parsedRuleSet, error) {
	if prs, ok := p.sets[name]; ok {
		return prs, nil
	}
	low := strings.ToLower(name)
	var found *parsedRuleSet
	for key, prs := range p.sets {
		if strings.ToLower(key) != low {
			continue
		}
		if found != nil {
			return nil, errors.New("ambiguous rule set")
		}
		found = prs
	}
	if found == nil {
		return nil, errors.New("missing rule set")
	}
	return found, nil
}

func (p *textParser) parseTypedRule(upper string, fields []string, requirePolicy bool) (setRule, string, bool, error) {
	var sr setRule
	policy := ""
	hasPolicy := false

	switch upper {
	case "DOMAIN", "HOST", "DOMAIN-SUFFIX", "HOST-SUFFIX", "DOMAIN-KEYWORD", "HOST-KEYWORD":
		if len(fields) < 2 || len(fields) > 3 || fields[1] == "" {
			return sr, "", false, errors.New("invalid rule")
		}
		if len(fields) == 3 {
			if fields[2] == "" {
				return sr, "", false, errors.New("invalid rule")
			}
			policy, hasPolicy = fields[2], true
		}
		if requirePolicy && !hasPolicy {
			return sr, "", false, errors.New("missing policy")
		}
		switch upper {
		case "DOMAIN", "HOST":
			name, err := normalizeDomain(fields[1])
			if err != nil {
				return sr, "", false, errors.New("invalid domain")
			}
			sr.kind, sr.value = ruleKindExact, name
		case "DOMAIN-SUFFIX", "HOST-SUFFIX":
			name, err := normalizeDomain(fields[1])
			if err != nil {
				return sr, "", false, errors.New("invalid domain suffix")
			}
			sr.kind, sr.value = ruleKindSuffix, name
		default:
			kw, err := normalizeKeyword(fields[1])
			if err != nil {
				return sr, "", false, errors.New("invalid domain keyword")
			}
			sr.kind, sr.value = ruleKindKeyword, kw
		}
	case "DOMAIN-REGEX", "HOST-REGEX":
		if len(fields) < 2 {
			return sr, "", false, errors.New("invalid regex rule")
		}
		pattern := fields[1]
		if len(fields) >= 3 {
			policy, hasPolicy = fields[len(fields)-1], true
			pattern = strings.Join(fields[1:len(fields)-1], ",")
			if policy == "" {
				return sr, "", false, errors.New("invalid regex rule")
			}
		}
		if requirePolicy && !hasPolicy {
			return sr, "", false, errors.New("missing policy")
		}
		if pattern == "" || len(pattern) > maxRegexPatternLen {
			return sr, "", false, errors.New("invalid regex")
		}
		if p.regexCount >= maxRegexRules {
			return sr, "", false, errors.New("too many regex rules")
		}
		re, err := regexp.Compile(pattern)
		if err != nil {
			return sr, "", false, errors.New("invalid regex")
		}
		p.regexCount++
		sr.kind, sr.re = ruleKindRegex, re
	case "IP-CIDR", "IP-CIDR6", "IP6-CIDR":
		if len(fields) < 2 || fields[1] == "" {
			return sr, "", false, errors.New("invalid cidr rule")
		}
		switch len(fields) {
		case 2:
		case 3:
			if !strings.EqualFold(fields[2], "no-resolve") {
				if fields[2] == "" {
					return sr, "", false, errors.New("invalid cidr rule")
				}
				policy, hasPolicy = fields[2], true
			}
		case 4:
			if !strings.EqualFold(fields[3], "no-resolve") || fields[2] == "" {
				return sr, "", false, errors.New("invalid cidr rule")
			}
			policy, hasPolicy = fields[2], true
		default:
			return sr, "", false, errors.New("invalid cidr rule")
		}
		if requirePolicy && !hasPolicy {
			return sr, "", false, errors.New("missing policy")
		}
		prefix, err := parseCanonicalPrefix(fields[1])
		if err != nil {
			return sr, "", false, errors.New("invalid cidr")
		}
		switch upper {
		case "IP-CIDR":
			if !prefix.Addr().Is4() {
				return sr, "", false, errors.New("invalid IPv4 cidr")
			}
		default:
			if !prefix.Addr().Is6() || prefix.Addr().Is4In6() {
				return sr, "", false, errors.New("invalid IPv6 cidr")
			}
		}
		sr.kind, sr.prefix = ruleKindCIDR, prefix
	default:
		return sr, "", false, errors.New("unknown rule type")
	}
	return sr, policy, hasPolicy, nil
}

func parsePureSetRule(fields []string) (setRule, string, bool, error) {
	var sr setRule
	if len(fields) == 0 || fields[0] == "" || len(fields) > 2 {
		return sr, "", false, errors.New("invalid rule")
	}
	first := fields[0]
	policy := ""
	hasPolicy := false
	if len(fields) == 2 {
		if fields[1] == "" {
			return sr, "", false, errors.New("invalid rule")
		}
		if !strings.EqualFold(fields[1], "no-resolve") {
			policy, hasPolicy = fields[1], true
		} else if !strings.Contains(first, "/") {
			return sr, "", false, errors.New("invalid rule")
		}
	}
	if strings.Contains(first, "/") {
		prefix, err := parseCanonicalPrefix(first)
		if err != nil {
			return sr, "", false, errors.New("invalid cidr")
		}
		sr.kind, sr.prefix = ruleKindCIDR, prefix
		return sr, policy, hasPolicy, nil
	}
	name, err := normalizeDomain(first)
	if err != nil {
		return sr, "", false, errors.New("invalid domain")
	}
	sr.kind, sr.value = ruleKindSuffix, name
	return sr, policy, hasPolicy, nil
}

func (p *textParser) parseSetBody(body string) (*parsedRuleSet, error) {
	if len(body) > maxRuleSetBytes {
		return nil, errors.New("route: ruleSets too large")
	}
	lines := splitRuleLines(body)
	rules := make([]setRule, 0)
	for i, raw := range lines {
		lineNo := i + 1
		s := strings.TrimSpace(raw)
		if isIgnoredRuleLine(s) {
			continue
		}
		if isRuleSectionHeader(s) {
			continue
		}
		if strings.HasPrefix(s, "[") {
			return nil, fmt.Errorf("route: ruleSets line %d: invalid section", lineNo)
		}
		if _, isMatch, matchErr := matchLineRest(s); isMatch {
			if matchErr != nil {
				return nil, fmt.Errorf("route: ruleSets line %d: invalid rule", lineNo)
			}
			return nil, fmt.Errorf("route: ruleSets line %d: MATCH is not allowed", lineNo)
		}
		fields := splitRuleFields(s)
		if len(fields) == 0 || fields[0] == "" {
			return nil, fmt.Errorf("route: ruleSets line %d: invalid rule", lineNo)
		}
		fields, limit, modErr := splitRuleModifiers(fields)
		if modErr != nil || len(fields) == 0 || fields[0] == "" {
			return nil, fmt.Errorf("route: ruleSets line %d: invalid rule", lineNo)
		}
		upper := strings.ToUpper(fields[0])
		switch upper {
		case "FINAL":
			return nil, fmt.Errorf("route: ruleSets line %d: FINAL is not allowed", lineNo)
		case "RULE-SET", "GEOIP", "GEOSITE":
			return nil, fmt.Errorf("route: ruleSets line %d: nested rule sets are not allowed", lineNo)
		}
		var (
			sr        setRule
			policy    string
			hasPolicy bool
			err       error
		)
		switch upper {
		case "DOMAIN", "HOST", "DOMAIN-SUFFIX", "HOST-SUFFIX", "DOMAIN-KEYWORD", "HOST-KEYWORD",
			"DOMAIN-REGEX", "HOST-REGEX", "IP-CIDR", "IP-CIDR6", "IP6-CIDR":
			sr, policy, hasPolicy, err = p.parseTypedRule(upper, fields, false)
			sr.limit = limit
		default:
			sr, policy, hasPolicy, err = parsePureSetRule(fields)
		}
		if err != nil {
			return nil, fmt.Errorf("route: ruleSets line %d: %s", lineNo, err.Error())
		}
		if hasPolicy {
			if _, err := p.resolvePolicy(policy); err != nil {
				return nil, fmt.Errorf("route: ruleSets line %d: unknown policy", lineNo)
			}
		}
		if len(rules) >= maxRuleSetRules {
			return nil, fmt.Errorf("route: ruleSets line %d: too many rules", lineNo)
		}
		sr.line = lineNo
		rules = append(rules, sr)
	}
	return &parsedRuleSet{rules: rules}, nil
}

func (p *textParser) parseSetBodies(ruleSets map[string]string) error {
	keys := make([]string, 0, len(ruleSets))
	for key := range ruleSets {
		keys = append(keys, key)
	}
	sort.Strings(keys)
	for _, key := range keys {
		prs, err := p.parseSetBody(ruleSets[key])
		if err != nil {
			return err
		}
		p.sets[key] = prs
	}
	return nil
}

func ruleLineError(line int, msg string) error {
	return fmt.Errorf("route: ruleText line %d: %s", line, msg)
}

func compileRuleText(ruleText string, outbounds map[string]outbound.Config, groups map[string]string, ruleSets map[string]string) (*compiledText, error) {
	if len(ruleText) > maxTextBytes {
		return nil, errors.New("route: ruleText too large")
	}
	p := &textParser{
		outbounds: outbounds,
		groups:    groups,
		sets:      make(map[string]*parsedRuleSet),
	}
	if err := p.parseSetBodies(ruleSets); err != nil {
		return nil, err
	}

	result := &compiledText{}
	seq := 0
	ruleCount := 0
	appendRule := func(sr setRule, dest destination, outerLine int, onlyDomain, onlyIP bool) error {
		if onlyDomain && sr.kind == ruleKindCIDR {
			return fmt.Errorf("route: ruleText line %d: ruleSets line %d: invalid GEOSITE entry", outerLine, sr.line)
		}
		if onlyIP && sr.kind != ruleKindCIDR {
			return fmt.Errorf("route: ruleText line %d: ruleSets line %d: invalid GEOIP entry", outerLine, sr.line)
		}
		if ruleCount >= MaxTextRules {
			return ruleLineError(outerLine, "too many rules")
		}
		lr := logicalRule{order: seq, dest: dest, limit: sr.limit}
		switch sr.kind {
		case ruleKindExact:
			lr.domains = []domainMatcher{{value: sr.value}}
		case ruleKindSuffix:
			lr.domains = []domainMatcher{{suffix: true, value: sr.value}}
		case ruleKindKeyword:
			lr.domains = []domainMatcher{{keyword: true, value: sr.value}}
		case ruleKindRegex:
			lr.domains = []domainMatcher{{re: sr.re}}
		case ruleKindCIDR:
			lr.cidrs = []netip.Prefix{sr.prefix}
		default:
			return ruleLineError(outerLine, "invalid rule")
		}
		result.appendLogical(lr)
		seq++
		ruleCount++
		return nil
	}

	lines := splitRuleLines(ruleText)
	finalSeen := false
	for i, raw := range lines {
		lineNo := i + 1
		s := strings.TrimSpace(raw)
		if isIgnoredRuleLine(s) {
			continue
		}
		if isRuleSectionHeader(s) {
			continue
		}
		if strings.HasPrefix(s, "[") {
			return nil, ruleLineError(lineNo, "invalid section")
		}
		if matchPayload, isMatch, matchErr := matchLineRest(s); isMatch {
			if matchErr != nil {
				return nil, ruleLineError(lineNo, "invalid MATCH rule")
			}
			if finalSeen {
				return nil, ruleLineError(lineNo, "rule after FINAL")
			}
			if ruleCount >= MaxTextRules {
				return nil, ruleLineError(lineNo, "too many rules")
			}
			parts := strings.SplitN(matchPayload, "\x00", 2)
			if len(parts) != 2 {
				return nil, ruleLineError(lineNo, "invalid MATCH rule")
			}
			objVal, err := parseStrictJSON(parts[0])
			if err != nil {
				return nil, ruleLineError(lineNo, "invalid MATCH rule")
			}
			domains, cidrs, limit, err := p.parseMatchConditions(objVal)
			if err != nil {
				return nil, ruleLineError(lineNo, "invalid MATCH rule")
			}
			dest, err := p.resolvePolicy(parts[1])
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown policy")
			}
			result.appendLogical(logicalRule{order: seq, dest: dest, domains: domains, cidrs: cidrs, limit: limit})
			seq++
			ruleCount++
			continue
		}
		fields := splitRuleFields(s)
		if len(fields) == 0 || fields[0] == "" {
			return nil, ruleLineError(lineNo, "invalid rule")
		}
		fields, limit, modErr := splitRuleModifiers(fields)
		if modErr != nil || len(fields) == 0 || fields[0] == "" {
			return nil, ruleLineError(lineNo, "invalid rule modifier")
		}
		upper := strings.ToUpper(fields[0])
		if finalSeen {
			if upper == "FINAL" {
				return nil, ruleLineError(lineNo, "duplicate FINAL")
			}
			return nil, ruleLineError(lineNo, "rule after FINAL")
		}
		switch upper {
		case "FINAL":
			if len(fields) != 2 || fields[1] == "" {
				return nil, ruleLineError(lineNo, "invalid FINAL")
			}
			dest, err := p.resolveFinalPolicy(fields[1])
			if err != nil {
				return nil, ruleLineError(lineNo, "invalid FINAL policy")
			}
			result.defaultDest = dest
			finalSeen = true
		case "RULE-SET":
			if len(fields) != 3 || fields[1] == "" || fields[2] == "" {
				return nil, ruleLineError(lineNo, "invalid RULE-SET")
			}
			dest, err := p.resolvePolicy(fields[2])
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown policy")
			}
			prs, err := p.lookupSet(fields[1])
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown rule set")
			}
			for _, sr := range prs.rules {
				if err := appendRule(sr, dest, lineNo, false, false); err != nil {
					return nil, err
				}
			}
		case "GEOIP":
			if len(fields) < 3 || len(fields) > 4 || fields[1] == "" || fields[2] == "" {
				return nil, ruleLineError(lineNo, "invalid GEOIP")
			}
			if len(fields) == 4 && !strings.EqualFold(fields[3], "no-resolve") {
				return nil, ruleLineError(lineNo, "invalid GEOIP")
			}
			dest, err := p.resolvePolicy(fields[2])
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown policy")
			}
			prs, err := p.lookupSet("geoip:" + strings.ToLower(fields[1]))
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown rule set")
			}
			for _, sr := range prs.rules {
				if err := appendRule(sr, dest, lineNo, false, true); err != nil {
					return nil, err
				}
			}
		case "GEOSITE":
			if len(fields) != 3 || fields[1] == "" || fields[2] == "" {
				return nil, ruleLineError(lineNo, "invalid GEOSITE")
			}
			dest, err := p.resolvePolicy(fields[2])
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown policy")
			}
			prs, err := p.lookupSet("geosite:" + strings.ToLower(fields[1]))
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown rule set")
			}
			for _, sr := range prs.rules {
				if err := appendRule(sr, dest, lineNo, true, false); err != nil {
					return nil, err
				}
			}
		case "DOMAIN", "HOST", "DOMAIN-SUFFIX", "HOST-SUFFIX", "DOMAIN-KEYWORD", "HOST-KEYWORD",
			"DOMAIN-REGEX", "HOST-REGEX", "IP-CIDR", "IP-CIDR6", "IP6-CIDR":
			sr, policy, hasPolicy, err := p.parseTypedRule(upper, fields, true)
			if err != nil {
				return nil, ruleLineError(lineNo, err.Error())
			}
			if !hasPolicy {
				return nil, ruleLineError(lineNo, "missing policy")
			}
			dest, err := p.resolvePolicy(policy)
			if err != nil {
				return nil, ruleLineError(lineNo, "unknown policy")
			}
			sr.line = lineNo
			sr.limit = limit
			if err := appendRule(sr, dest, lineNo, false, false); err != nil {
				return nil, err
			}
		default:
			return nil, ruleLineError(lineNo, "unknown rule type")
		}
	}
	if !finalSeen {
		return nil, fmt.Errorf("route: ruleText line %d: missing FINAL", len(lines))
	}
	return result, nil
}
