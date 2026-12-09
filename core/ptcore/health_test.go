package ptcore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"reflect"
	"strings"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/tailscale/ipn"
)

func TestHealthApplies(t *testing.T) {
	running := ipn.Running.String()
	cases := []struct {
		mode, tailnet string
		want          bool
	}{
		{ModeProxy, tailnetDisabled, true},
		{ModeBoth, running, true},
		{ModeBoth, ipn.NeedsLogin.String(), false},
		{ModeBoth, ipn.Starting.String(), false},
		{ModeTailnet, running, false},
		{"", "Stopped", false},
	}
	for _, c := range cases {
		if got := healthApplies(c.mode, c.tailnet); got != c.want {
			t.Errorf("healthApplies(%q, %q) = %v, want %v", c.mode, c.tailnet, got, c.want)
		}
	}
}

func TestHealthDue(t *testing.T) {
	now := time.Unix(1000, 0)
	if !healthDue(false, time.Time{}, now) {
		t.Error("never checked: due")
	}
	if healthDue(false, now.Add(-10*time.Second), now) {
		t.Error("checked 10 s ago, not forced: not due")
	}
	if !healthDue(true, now.Add(-10*time.Second), now) {
		t.Error("forced: due")
	}
	if !healthDue(false, now.Add(-healthFresh), now) {
		t.Error("exactly healthFresh ago: due")
	}
}

func TestPushSampleKeepsLastFive(t *testing.T) {
	hist := map[string][]sample{}
	var got []sample
	for i := 1; i <= 7; i++ {
		got = pushSample(hist, "domestic", sample{OK: i%2 == 0, MS: i})
	}
	want := []sample{{false, 3}, {true, 4}, {false, 5}, {true, 6}, {false, 7}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
	// 返回的是拷贝：改它不影响下一次累计
	got[0].MS = 999
	if hist["domestic"][0].MS != 3 {
		t.Fatal("pushSample must return a copy")
	}
	if len(hist["overseas"]) != 0 {
		t.Fatal("keys are independent")
	}
}

type timeoutErr struct{}

func (timeoutErr) Error() string   { return "i/o timeout" }
func (timeoutErr) Timeout() bool   { return true }
func (timeoutErr) Temporary() bool { return true }

func TestClassifyErr(t *testing.T) {
	if got := classifyErr(context.DeadlineExceeded); got != errTimeout {
		t.Errorf("deadline: %q", got)
	}
	if got := classifyErr(fmt.Errorf("get: %w", timeoutErr{})); got != errTimeout {
		t.Errorf("net timeout: %q", got)
	}
	if got := classifyErr(errors.New("connection refused")); got != errDial {
		t.Errorf("refused: %q", got)
	}
}

func TestReversedChain(t *testing.T) {
	// mihomo 记的链：实际节点在前，外层组在后
	got := reversedChain(C.Chain{"us-lax", "SUB", "PROXY"})
	if !reflect.DeepEqual(got, []string{"PROXY", "SUB", "us-lax"}) {
		t.Fatalf("got %v", got)
	}
	if got := reversedChain(nil); len(got) != 0 {
		t.Fatalf("nil chain: %v", got)
	}
}

func TestPeerForHost(t *testing.T) {
	peers := []tailnetPeer{
		{Name: "hu", IPs: []string{"100.64.0.2", "fd7a:115c:a1e0::2"}, Path: pathDirect},
		{Name: "tc-u-se", IPs: []string{"100.64.0.9"}, Path: pathRelay, Relay: "hkg"},
	}
	cases := []struct {
		name    string
		host    string
		hostIPs []netip.Addr
		want    string
		ok      bool
	}{
		{"ip literal", "100.64.0.9", nil, "tc-u-se", true},
		{"hosts entry", "front.example", []netip.Addr{netip.MustParseAddr("100.64.0.2")}, "hu", true},
		{"machine name", "tc-u-se", nil, "tc-u-se", true},
		{"magicdns name", "TC-U-SE.tail1234.ts.net", nil, "tc-u-se", true},
		{"unknown", "elsewhere", nil, "", false},
		{"ipv6 literal", "fd7a:115c:a1e0::2", nil, "hu", true},
	}
	for _, c := range cases {
		p, ok := peerForHost(c.host, c.hostIPs, peers)
		if ok != c.ok || p.Name != c.want {
			t.Errorf("%s: got (%q, %v), want (%q, %v)", c.name, p.Name, ok, c.want, c.ok)
		}
	}
}

func TestFrontHops(t *testing.T) {
	groups := map[string]bool{"FRONT-GROUP": true}
	isGroup := func(n string) bool { return groups[n] }
	cases := []struct {
		chain  []string
		fronts []string
		tsNext string
	}{
		{[]string{"ts", "front", "exit"}, []string{"front"}, "front"},
		{[]string{"ts", "exit"}, nil, "exit"},
		{[]string{"exit"}, nil, ""},
		{[]string{"front", "exit"}, []string{"front"}, ""},
		{[]string{"ts", "front1", "FRONT-GROUP", "exit"}, []string{"front1"}, "front1"},
		{nil, nil, ""},
	}
	for _, c := range cases {
		fronts, tsNext := frontHops(c.chain, isGroup)
		if !reflect.DeepEqual(fronts, c.fronts) || tsNext != c.tsNext {
			t.Errorf("frontHops(%v) = (%v, %q), want (%v, %q)", c.chain, fronts, tsNext, c.fronts, c.tsNext)
		}
	}
}

func TestConfirmOnlyHopsOnTheMeasuredRoute(t *testing.T) {
	h := healthJSON{Tailnet: &tailnetHopJSON{}, Fronts: []frontJSON{
		{Name: "restricted"}, {Name: "measured", OK: true, MS: 40}, {Name: "standby"},
	}}
	confirmRouteHops(&h, []string{"restricted", "measured"}, "restricted")
	if !h.Tailnet.ViaExit || !h.Fronts[0].ViaExit || h.Fronts[0].MS != 0 || h.Fronts[1].ViaExit || h.Fronts[2].ViaExit {
		t.Fatalf("unexpected route evidence: %+v", h)
	}
}

func TestWithMissing(t *testing.T) {
	got := withMissing([]string{"f1"}, []string{"f1", "f2", "", "f3", "f2"})
	if want := []string{"f1", "f2", "f3"}; !reflect.DeepEqual(got, want) {
		t.Errorf("withMissing = %v, want %v", got, want)
	}
	if got := withMissing(nil, nil); len(got) != 0 {
		t.Errorf("empty: %v", got)
	}
}

func TestExitFrontCandidates(t *testing.T) {
	all := frontTestProxies(t)
	if got, want := exitFrontCandidates(all, []string{tsProxyName, "f1", "EXIT"}), []string{"f1", "f2"}; !reflect.DeepEqual(got, want) {
		t.Errorf("candidates = %v, want %v", got, want)
	}
	if got := exitFrontCandidates(all, []string{tsProxyName, "f1"}); got != nil {
		t.Errorf("leaf without a front group: %v", got)
	}
	if got := exitFrontCandidates(all, nil); got != nil {
		t.Errorf("no chain: %v", got)
	}
}

func TestHostOf(t *testing.T) {
	if got := hostOf(domesticURL); got != "www.baidu.com" {
		t.Errorf("domestic: %q", got)
	}
	if got := hostOf(overseasURL); got != "www.google.com" {
		t.Errorf("overseas: %q", got)
	}
}

func TestHealthJSONWhenNeverChecked(t *testing.T) {
	mu.Lock()
	resetHealthLocked()
	mu.Unlock()
	var m map[string]any
	if err := json.Unmarshal([]byte(Health()), &m); err != nil {
		t.Fatal(err)
	}
	if m["checking"] != false || m["at"] != float64(0) {
		t.Fatalf("got %v", m)
	}
	if fronts, ok := m["fronts"].([]any); !ok || len(fronts) != 0 {
		t.Fatalf("fronts must be an empty array, got %v", m["fronts"])
	}
	for _, k := range []string{"domestic", "proxy", "overseas", "tailnet", "baseline"} {
		if _, ok := m[k]; ok {
			t.Errorf("%s must be omitted before the first round", k)
		}
	}
}

func TestHealthJSONShape(t *testing.T) {
	hop := &tailnetHopJSON{checkJSON: checkJSON{OK: true, MS: 38, Hist: []sample{{true, 38}}}, Peer: "tc-u-se", Path: pathDirect}
	h := healthJSON{
		At:       1,
		Domestic: &checkJSON{OK: true, MS: 46, Code: 200, Rule: "RuleSet", Payload: "cn", Chain: []string{"DIRECT"}, Hist: []sample{{true, 46}}},
		Overseas: &checkJSON{Err: errStatus, Code: 403, Hist: []sample{{false, 0}}},
		Tailnet:  hop,
		Fronts:   []frontJSON{{Name: "front", OK: true, MS: 121}},
	}
	b, _ := json.Marshal(h)
	js := string(b)
	for _, want := range []string{
		`"domestic":{"ok":true,"ms":46,"code":200,"rule":"RuleSet","payload":"cn","chain":["DIRECT"],"hist":[{"ok":true,"ms":46}]}`,
		`"overseas":{"ok":false,"ms":0,"code":403,"err":"status","hist":[{"ok":false,"ms":0}]}`,
		`"tailnet":{"ok":true,"ms":38,"hist":[{"ok":true,"ms":38}],"peer":"tc-u-se","path":"direct","relay":""}`,
		`"fronts":[{"name":"front","ok":true,"ms":121}]`,
	} {
		if !strings.Contains(js, want) {
			t.Errorf("missing %s in %s", want, js)
		}
	}
}

func TestCheckHealthNotRunning(t *testing.T) {
	if err := CheckHealth(true); err == nil {
		t.Fatal("expected error when not running")
	}
	if got := Traffic(); got != `{"up":0,"down":0}` {
		t.Fatalf("traffic when not running: %s", got)
	}
}

func TestStateJSONHasHealthRev(t *testing.T) {
	js := marshal(state{VPN: "running", HealthRev: 3})
	if !strings.Contains(js, `"healthRev":3`) {
		t.Fatalf("got %s", js)
	}
}
