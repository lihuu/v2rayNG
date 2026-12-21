package route

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/netip"
	"strings"

	"v2raynew/engine/outbound"
)

const (
	PreflightStatusReady   = "ready"
	PreflightStatusPending = "pending_resolution"
	PreflightStatusError   = "error"
)

// PreflightResult is the privacy-safe result of compiling rules without a TUN
// descriptor, network access, resolution, or dialing.
type PreflightResult struct {
	Version            int                  `json:"version"`
	Status             string               `json:"status"`
	ConfigReady        bool                 `json:"configReady"`
	PendingResolution  bool                 `json:"pendingResolution"`
	PendingOutboundIDs []string             `json:"pendingOutboundIds,omitempty"`
	RuleText           RuleStats            `json:"ruleText"`
	RuleSets           map[string]RuleStats `json:"ruleSets,omitempty"`
	FinalLine          int                  `json:"finalLine,omitempty"`
}

// ExplainResult is a prediction from the same compiled decision as Serve. It
// never claims to be the actual observed outbound of an existing connection.
type ExplainResult struct {
	Version           int    `json:"version"`
	Network           string `json:"network"`
	Port              int    `json:"port"`
	ExpectedAction    string `json:"expectedAction"`
	PolicyAlias       string `json:"policyAlias,omitempty"`
	OutboundID        string `json:"outboundId,omitempty"`
	SourceID          string `json:"sourceId"`
	TopLine           int    `json:"topLine,omitempty"`
	SetLine           int    `json:"setLine,omitempty"`
	Matched           bool   `json:"matched"`
	PendingResolution bool   `json:"pendingResolution,omitempty"`
}

type preflightResponse struct {
	OK                 bool                 `json:"ok"`
	Status             string               `json:"status"`
	Error              string               `json:"error,omitempty"`
	SourceID           string               `json:"sourceId,omitempty"`
	TopLine            int                  `json:"topLine,omitempty"`
	SetLine            int                  `json:"setLine,omitempty"`
	Stats              *RuleStats           `json:"stats,omitempty"`
	Version            int                  `json:"version,omitempty"`
	ConfigReady        bool                 `json:"configReady"`
	PendingResolution  bool                 `json:"pendingResolution,omitempty"`
	PendingOutboundIDs []string             `json:"pendingOutboundIds,omitempty"`
	RuleText           *RuleStats           `json:"ruleText,omitempty"`
	RuleSets           map[string]RuleStats `json:"ruleSets,omitempty"`
	FinalLine          int                  `json:"finalLine,omitempty"`
}

type explainResponse struct {
	OK                bool   `json:"ok"`
	Status            string `json:"status"`
	Error             string `json:"error,omitempty"`
	SourceID          string `json:"sourceId,omitempty"`
	TopLine           int    `json:"topLine,omitempty"`
	SetLine           int    `json:"setLine,omitempty"`
	Version           int    `json:"version,omitempty"`
	Network           string `json:"network,omitempty"`
	Port              int    `json:"port,omitempty"`
	ExpectedAction    string `json:"expectedAction,omitempty"`
	PolicyAlias       string `json:"policyAlias,omitempty"`
	OutboundID        string `json:"outboundId,omitempty"`
	Matched           bool   `json:"matched"`
	PendingResolution bool   `json:"pendingResolution,omitempty"`
}

func redactedOutboundID(name string) string {
	sum := sha256.Sum256([]byte(name))
	return "outbound-" + hex.EncodeToString(sum[:6])
}

func validPendingServer(server string) bool {
	if server == "" || strings.TrimSpace(server) != server {
		return false
	}
	if _, err := netip.ParseAddr(server); err == nil {
		return false
	}
	_, err := normalizeDomain(server)
	return err == nil
}

// validateOutboundForConfig validates credentials and all outbound fields
// exactly like activation. In preflight/explain mode a syntactically valid
// domain server is reported as pending resolution instead of being dialed or
// faked; credentials are still fully validated and activation remains strict.
func validateOutboundForConfig(cfg outbound.Config, allowPending bool) (bool, error) {
	if err := cfg.Validate(); err == nil {
		return false, nil
	} else if !allowPending || !validPendingServer(cfg.Server) {
		return false, err
	}
	check := cfg
	check.Server = "127.0.0.1"
	if err := check.Validate(); err != nil {
		return false, err
	}
	return true, nil
}

func actionName(kind actionKind) string {
	switch kind {
	case actionDirect:
		return "direct"
	case actionReject:
		return "reject"
	case actionProxy:
		return "proxy"
	default:
		return "invalid"
	}
}

// Preflight compiles rules and policy symbols without a TUN, DNS resolution or
// dialing. Ready means full activation validation passed; pending_resolution
// means rule/policy syntax passed but at least one node endpoint is unresolved.
func Preflight(input string) (PreflightResult, error) {
	e, report, err := parseConfigOptions(input, true)
	if err != nil {
		return PreflightResult{}, err
	}
	e.Close()
	return *report, nil
}

// PreflightJSON returns a JSON envelope suitable for JNI/Java callers. Errors
// stay structured and never include rule bodies, domains, nodes or credentials.
func PreflightJSON(input string) string {
	report, err := Preflight(input)
	resp := preflightResponse{OK: err == nil}
	if err != nil {
		resp.Status = PreflightStatusError
		resp.Error = err.Error()
		var re *RouteError
		if errors.As(err, &re) {
			resp.SourceID = sanitizeSourceID(re.SourceID)
			resp.TopLine = re.TopLine
			resp.SetLine = re.SetLine
			if re.Stats != nil {
				st := *re.Stats
				resp.Stats = &st
			}
		}
	} else {
		resp.Status = report.Status
		resp.Version = report.Version
		resp.ConfigReady = report.ConfigReady
		resp.PendingResolution = report.PendingResolution
		resp.PendingOutboundIDs = report.PendingOutboundIDs
		st := report.RuleText
		resp.RuleText = &st
		resp.RuleSets = report.RuleSets
		resp.FinalLine = report.FinalLine
	}
	raw, _ := json.Marshal(resp)
	return string(raw)
}

// Explain compiles candidate rules without TUN/dial and predicts the action,
// policy alias, redacted stable outbound ID and rule source for one domain/IP,
// port and TCP/UDP context. It uses the same winner as live Serve.
func Explain(input, host, network string, port int) (ExplainResult, error) {
	e, _, err := parseConfigOptions(input, true)
	if err != nil {
		return ExplainResult{}, err
	}
	defer e.Close()
	return e.Explain(host, network, port)
}

// Explain predicts a connection decision on an already compiled engine using
// the same winner as Serve. It performs no dialing.
func (e *Engine) Explain(host, network string, port int) (ExplainResult, error) {
	if network != "tcp" && network != "udp" {
		return ExplainResult{}, errors.New("route: unsupported network")
	}
	if port < 1 || port > 65535 {
		return ExplainResult{}, errors.New("route: invalid port")
	}
	if host == "" || hasControlByte(host) {
		return ExplainResult{}, errors.New("route: invalid target host")
	}
	dec, err := e.decideConnection(network, host, port)
	if err != nil {
		return ExplainResult{}, err
	}
	res := ExplainResult{
		Version:           Version,
		Network:           network,
		Port:              port,
		ExpectedAction:    actionName(dec.dest.kind),
		PolicyAlias:       dec.dest.alias,
		SourceID:          dec.source.SourceID,
		TopLine:           dec.source.TopLine,
		SetLine:           dec.source.SetLine,
		Matched:           dec.matched,
		PendingResolution: e.pendingResolution,
	}
	if res.ExpectedAction == "direct" && res.PolicyAlias == "" {
		res.PolicyAlias = "DIRECT"
	}
	if res.ExpectedAction == "reject" && res.PolicyAlias == "" {
		res.PolicyAlias = "REJECT"
	}
	if dec.dest.kind == actionProxy {
		res.OutboundID = redactedOutboundID(dec.dest.proxy.Name)
	}
	return res, nil
}

// ExplainJSON returns a JSON envelope for JNI/Java callers.
func ExplainJSON(input, host, network string, port int) string {
	res, err := Explain(input, host, network, port)
	resp := explainResponse{OK: err == nil}
	if err != nil {
		resp.Status = PreflightStatusError
		resp.Error = err.Error()
		var re *RouteError
		if errors.As(err, &re) {
			resp.SourceID = sanitizeSourceID(re.SourceID)
			resp.TopLine = re.TopLine
			resp.SetLine = re.SetLine
		}
	} else {
		resp.Status = "ok"
		resp.Version = res.Version
		resp.Network = res.Network
		resp.Port = res.Port
		resp.ExpectedAction = res.ExpectedAction
		resp.PolicyAlias = res.PolicyAlias
		resp.OutboundID = res.OutboundID
		resp.SourceID = res.SourceID
		resp.TopLine = res.TopLine
		resp.SetLine = res.SetLine
		resp.Matched = res.Matched
		resp.PendingResolution = res.PendingResolution
	}
	raw, _ := json.Marshal(resp)
	return string(raw)
}

type connectionDecision struct {
	dest         destination
	source       ruleSource
	matched      bool
	resolvedHost string
	isDomain     bool
	preferV4     bool
	directAddr   netip.Addr
	haveDirectIP bool
}

// decideConnection is the single target/rule decision shared by Serve and
// Explain. FakeIP reverse maps to the domain and never matches IP rules.
func (e *Engine) decideConnection(network, host string, port int) (connectionDecision, error) {
	var dec connectionDecision
	if addr, err := netip.ParseAddr(host); err == nil {
		if addr.Zone() != "" {
			return dec, errors.New("route: invalid target address")
		}
		if addr.Is4In6() {
			addr = addr.Unmap()
		}
		if slot, fakeSpace := fakeSlotFromAddr(addr); fakeSpace {
			domain, ok := e.fake.lookupSlot(slot)
			if !ok {
				dec.dest = destination{kind: actionReject, alias: "REJECT"}
				dec.source = ruleSource{SourceID: "fakeip"}
				dec.matched = true
				return dec, nil
			}
			d := e.matchDomainDecision(domain, network, port, false)
			dec.dest, dec.source, dec.matched = d.dest, d.source, d.matched
			dec.resolvedHost = domain
			dec.isDomain = true
			dec.preferV4 = addr.Is4()
			return dec, nil
		}
		d := e.matchIPDecision(addr, network, port)
		dialHost := addr.String()
		if e.realAssociations != nil {
			if name, ok := e.realAssociations.lookup(addr); ok {
				domain := e.matchDomainDecision(name, network, port, false)
				// A real DNS response remains a genuine IP. Only when the
				// domain determines the proxy route (or both use FINAL),
				// preserve the original name on the remote proxy request.
				// An explicit IP match always retains its numeric target.
				if domain.order < d.order || (!d.matched && !domain.matched) {
					d = domain
					if d.dest.kind == actionProxy {
						dialHost = name
					}
				}
			} else if shared, ok := e.realAssociations.lookupSharedDirect(addr); ok && e.fakeIPEnabled && shared.order < d.order {
				// No invented hostname. Only all-DIRECT observations can beat a later IP rule.
				d = shared
			}
		}
		dec.dest, dec.source, dec.matched = d.dest, d.source, d.matched
		dec.resolvedHost = dialHost
		dec.directAddr = addr
		dec.haveDirectIP = true
		return dec, nil
	}
	name, err := normalizeDomain(host)
	if err != nil {
		return dec, errors.New("route: invalid target host")
	}
	d := e.matchDomainDecision(name, network, port, false)
	dec.dest, dec.source, dec.matched = d.dest, d.source, d.matched
	dec.resolvedHost = name
	dec.isDomain = true
	return dec, nil
}
