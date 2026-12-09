package ptcore

import (
	"encoding/json"
	"reflect"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
)

func dialers(m map[string]string, known ...string) func(string) (string, bool) {
	k := map[string]bool{}
	for n := range m {
		k[n] = true
	}
	for _, n := range known {
		k[n] = true
	}
	return func(name string) (string, bool) {
		if !k[name] {
			return "", false
		}
		return m[name], true
	}
}

// selections 是 chainOf 的 selectedOf：组名 → 当前选中的成员，不在表里的返回空串。
func selections(m map[string]string) func(string) string {
	return func(name string) string { return m[name] }
}

func TestChainOf(t *testing.T) {
	cases := []struct {
		name     string
		member   string
		dialer   func(string) (string, bool)
		selected map[string]string
		want     []string
	}{
		{
			"三跳",
			"us-lax",
			dialers(map[string]string{"us-lax": "front", "front": "ts"}, "ts"),
			nil,
			[]string{"ts", "front", "us-lax"},
		},
		{
			"没有 dialer-proxy",
			"solo",
			dialers(map[string]string{"solo": ""}),
			nil,
			[]string{"solo"},
		},
		{
			"环被截断",
			"a",
			dialers(map[string]string{"a": "b", "b": "c", "c": "a"}),
			nil,
			[]string{"c", "b", "a"},
		},
		{
			"自己指向自己",
			"a",
			dialers(map[string]string{"a": "a"}),
			nil,
			[]string{"a"},
		},
		{
			"引用了不存在的名字",
			"a",
			dialers(map[string]string{"a": "ghost"}),
			nil,
			[]string{"a"},
		},
		{
			"名字含空格和中文",
			"节点 一",
			dialers(map[string]string{"节点 一": "前置 节点"}, "前置 节点"),
			nil,
			[]string{"前置 节点", "节点 一"},
		},
		{
			"前置是组，组里选中 ts",
			"EXIT",
			dialers(map[string]string{"EXIT": "FRONT"}, "FRONT", "ts", "relay"),
			map[string]string{"FRONT": "ts"},
			[]string{"ts", "EXIT"},
		},
		{
			"前置组选中的节点自己还有前置",
			"EXIT",
			dialers(map[string]string{"EXIT": "FRONT", "relay": "ts"}, "FRONT", "ts"),
			map[string]string{"FRONT": "relay"},
			[]string{"ts", "relay", "EXIT"},
		},
		{
			"前置组里选中的还是组",
			"EXIT",
			dialers(map[string]string{"EXIT": "FRONT"}, "FRONT", "INNER", "ts"),
			map[string]string{"FRONT": "INNER", "INNER": "ts"},
			[]string{"ts", "EXIT"},
		},
		{
			"前置组里选中的叶子还有前置（select 包自动组，同 mba 的写法）",
			"EXIT",
			dialers(map[string]string{"EXIT": "front", "f1": "ts", "f2": "ts"}, "front", "front-auto", "ts"),
			map[string]string{"front": "front-auto", "front-auto": "f2"},
			[]string{"ts", "f2", "EXIT"},
		},
		{
			"前置组没有唯一选中项（负载均衡）",
			"EXIT",
			dialers(map[string]string{"EXIT": "LB"}, "LB", "ts"),
			nil,
			[]string{"LB", "EXIT"},
		},
		{
			"成员自己是组时不往里走",
			"REGION",
			dialers(map[string]string{"REGION": "", "A": "ts"}, "ts"),
			map[string]string{"REGION": "A"},
			[]string{"REGION"},
		},
		{
			"组选中的成员绕回链里已有的节点",
			"EXIT",
			dialers(map[string]string{"EXIT": "FRONT"}, "FRONT"),
			map[string]string{"FRONT": "EXIT"},
			[]string{"FRONT", "EXIT"},
		},
		{
			"组选中了不存在的名字",
			"EXIT",
			dialers(map[string]string{"EXIT": "FRONT"}, "FRONT"),
			map[string]string{"FRONT": "ghost"},
			[]string{"FRONT", "EXIT"},
		},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := chainOf(c.member, c.dialer, selections(c.selected)); !reflect.DeepEqual(got, c.want) {
				t.Errorf("chain = %v, want %v", got, c.want)
			}
		})
	}
}

// 真实的上游组：dialer-proxy 指向 select / fallback / url-test 组时取它的选中项，负载均衡没有唯一选中项。
func TestChainThroughRealGroups(t *testing.T) {
	ts, relay := dnsTestNode(tsProxyName), dnsTestNode("relay")
	exit := dnsTestNode("EXIT")
	exit.dialer = "FRONT"
	for _, kind := range []string{"select", "fallback", "url-test"} {
		front := dnsTestGroup(t, "FRONT", kind, ts, relay)
		all := map[string]C.Proxy{"EXIT": exit, "FRONT": front, tsProxyName: ts, "relay": relay}
		got := chainOf("EXIT", dialerLookup(all), selectedLookup(all))
		if want := []string{tsProxyName, "EXIT"}; !reflect.DeepEqual(got, want) {
			t.Errorf("%s: chain = %v, want %v", kind, got, want)
		}
	}
	lb := dnsTestGroup(t, "FRONT", "load-balance", ts, relay)
	all := map[string]C.Proxy{"EXIT": exit, "FRONT": lb, tsProxyName: ts, "relay": relay}
	if got, want := chainOf("EXIT", dialerLookup(all), selectedLookup(all)), []string{"FRONT", "EXIT"}; !reflect.DeepEqual(got, want) {
		t.Errorf("load-balance: chain = %v, want %v", got, want)
	}
	if got := selectedLookup(all)("EXIT"); got != "" {
		t.Errorf("plain node has a selection: %q", got)
	}
}

func TestSnapshotNestedExit(t *testing.T) {
	all := frontTestProxies(t)
	auto := dnsTestGroup(t, "auto-exit", "fallback", all["EXIT"], all["EXIT2"])
	region := dnsTestGroup(t, "region", "select", auto, all["EXIT"])
	all["auto-exit"], all["region"] = auto, region
	l := newProxyLookups(all, map[string]string{"f1": "relay"})
	for _, member := range []C.Proxy{region, auto} {
		got := l.entry(member, defaultTestURL)
		if got.Name != member.Name() || got.Front != "front" || !reflect.DeepEqual(got.Chain, []string{"ts", "relay", "f1", "EXIT"}) {
			t.Errorf("unexpected snapshot: %+v", got)
		}
	}
}

func TestFrontGroupOf(t *testing.T) {
	groups := map[string]bool{"front": true, "LB": true, "PROXY": true}
	isGroup := func(n string) bool { return groups[n] }
	fronts := map[string]bool{"front": true}
	cases := []struct {
		name, member string
		dialer       func(string) (string, bool)
		want         string
	}{
		{"直接经前置组", "EXIT", dialers(map[string]string{"EXIT": "front"}, "front"), "front"},
		{"先经一个节点再到前置组", "EXIT", dialers(map[string]string{"EXIT": "relay", "relay": "front"}, "front"), "front"},
		{"前置是普通节点", "EXIT", dialers(map[string]string{"EXIT": "f1", "f1": "ts"}, "ts"), ""},
		{"第一个组不是前置组", "EXIT", dialers(map[string]string{"EXIT": "LB"}, "LB"), ""},
		{"没有 dialer-proxy", "EXIT", dialers(map[string]string{"EXIT": ""}), ""},
		{"成员自己是组", "PROXY", dialers(nil, "PROXY"), ""},
		{"环", "a", dialers(map[string]string{"a": "b", "b": "a"}), ""},
		{"不存在的名字", "a", dialers(map[string]string{"a": "ghost"}), ""},
	}
	for _, c := range cases {
		if got := frontGroupOf(c.member, c.dialer, isGroup, fronts); got != c.want {
			t.Errorf("%s: front = %q, want %q", c.name, got, c.want)
		}
	}
}

func TestResolveSelected(t *testing.T) {
	sel := selections(map[string]string{"front": "front-auto", "front-auto": "f2", "loop": "loop2", "loop2": "loop"})
	for _, c := range [][2]string{{"front", "f2"}, {"front-auto", "f2"}, {"f2", "f2"}, {"loop", "loop2"}} {
		if got := resolveSelected(c[0], sel); got != c[1] {
			t.Errorf("resolveSelected(%q) = %q, want %q", c[0], got, c[1])
		}
	}
}

// frontTestProxies 搭一份 mba 写法的前置：front（select）= [front-auto（fallback）, f1, f2]，f1 / f2 经 ts；
// EXIT 经 front，PROXY = [EXIT]。bare 是裸的 fallback 前置，EXIT2 经它。
func frontTestProxies(t *testing.T) map[string]C.Proxy {
	t.Helper()
	ts := dnsTestNode(tsProxyName)
	f1, f2 := dnsTestNode("f1"), dnsTestNode("f2")
	f1.dialer, f2.dialer = tsProxyName, tsProxyName
	auto := dnsTestGroup(t, "front-auto", "fallback", f1, f2)
	front := dnsTestGroup(t, "front", "select", auto, f1, f2)
	bare := dnsTestGroup(t, "bare", "fallback", f1, f2)
	exit, exit2 := dnsTestNode("EXIT"), dnsTestNode("EXIT2")
	exit.dialer, exit2.dialer = "front", "bare"
	proxy := dnsTestGroup(t, "PROXY", "select", exit, exit2)
	return map[string]C.Proxy{
		tsProxyName: ts, "f1": f1, "f2": f2, "front-auto": auto, "front": front, "bare": bare,
		"EXIT": exit, "EXIT2": exit2, "PROXY": proxy,
	}
}

func TestFrontGroupSet(t *testing.T) {
	all := frontTestProxies(t)
	if got, want := frontGroupSet(all), map[string]bool{"front": true, "bare": true}; !reflect.DeepEqual(got, want) {
		t.Errorf("fronts = %v, want %v", got, want)
	}
	if got, want := groupNames(all), []string{"PROXY"}; !reflect.DeepEqual(got, want) {
		t.Errorf("groups = %v, want %v (front groups must not become exit groups)", got, want)
	}
	// 同时是别的组成员的组照旧是出口组：PROXY 的成员 EXIT 的 dialer-proxy 指向 HK，HK 又在 PROXY 里
	hk := dnsTestGroup(t, "HK", "select", dnsTestNode("hk1"))
	land := dnsTestNode("land")
	land.dialer = "HK"
	main := dnsTestGroup(t, "MAIN", "select", hk, land)
	all2 := map[string]C.Proxy{"HK": hk, "land": land, "MAIN": main}
	if got := frontGroupSet(all2); len(got) != 0 {
		t.Errorf("group used by another group is not a front: %v", got)
	}
}

func TestSnapshotFronts(t *testing.T) {
	all := frontTestProxies(t)
	got := snapshotFronts(all, nil)
	if len(got) != 2 || got[0].Name != "bare" || got[1].Name != "front" {
		t.Fatalf("fronts = %+v", got)
	}
	names := func(ps []proxyJSON) []string {
		var out []string
		for _, p := range ps {
			out = append(out, p.Name)
		}
		return out
	}
	bare, front := got[0], got[1]
	if bare.Selectable || bare.Auto != "bare" || bare.AutoType != "Fallback" || bare.Now != "" || bare.Use != "f1" ||
		!reflect.DeepEqual(names(bare.Proxies), []string{"f1", "f2"}) {
		t.Errorf("bare = %+v", bare)
	}
	if !front.Selectable || front.Type != "Selector" || front.Auto != "front-auto" || front.AutoType != "Fallback" ||
		front.Now != "front-auto" || front.Use != "f1" || !reflect.DeepEqual(names(front.Proxies), []string{"f1", "f2"}) {
		t.Errorf("front = %+v", front)
	}
	if c := front.Proxies[1].Chain; !reflect.DeepEqual(c, []string{tsProxyName, "f2"}) {
		t.Errorf("candidate chain = %v", c)
	}
	// 固定到 f2：Now、Use 都是它
	sel := all["front"].Adapter().(outboundgroup.SelectAble)
	if err := sel.Set("f2"); err != nil {
		t.Fatal(err)
	}
	front = snapshotFronts(all, nil)[1]
	if front.Now != "f2" || front.Use != "f2" {
		t.Errorf("pinned: now=%q use=%q", front.Now, front.Use)
	}
	// 出口的链路折掉组名，并标出前置组
	l := newProxyLookups(all, nil)
	e := l.entry(all["EXIT"], defaultTestURL)
	if !reflect.DeepEqual(e.Chain, []string{tsProxyName, "f2", "EXIT"}) || e.Front != "front" {
		t.Errorf("exit entry = %+v", e)
	}
	if e2 := l.entry(all["EXIT2"], defaultTestURL); e2.Front != "bare" {
		t.Errorf("exit2 front = %q", e2.Front)
	}
	if f := l.entry(all["f1"], defaultTestURL); f.Front != "" {
		t.Errorf("leaf front = %q", f.Front)
	}
}

func TestFrontCandidatesSelectOnlyWrapsAuto(t *testing.T) {
	f1, f2 := dnsTestNode("f1"), dnsTestNode("f2")
	auto := dnsTestGroup(t, "front-auto", "url-test", f1, f2)
	front := dnsTestGroup(t, "front", "select", auto)
	cands, a, selectable := frontCandidates(front)
	if selectable || a == nil || a.Name() != "front-auto" || len(cands) != 2 {
		t.Errorf("select wrapping only an auto group: selectable=%v auto=%v cands=%d", selectable, a, len(cands))
	}
	plain := dnsTestGroup(t, "plain", "select", f1, f2)
	cands, a, selectable = frontCandidates(plain)
	if !selectable || a != nil || len(cands) != 2 {
		t.Errorf("plain select: selectable=%v auto=%v cands=%d", selectable, a, len(cands))
	}
	lb := dnsTestGroup(t, "lb", "load-balance", f1, f2)
	if cands, _, _ := frontCandidates(lb); cands != nil {
		t.Errorf("load-balance has no candidates: %d", len(cands))
	}
}

func TestChainOfDepthLimit(t *testing.T) {
	m := map[string]string{}
	names := []string{"n0", "n1", "n2", "n3", "n4", "n5", "n6", "n7", "n8", "n9", "n10"}
	for i := 0; i+1 < len(names); i++ {
		m[names[i]] = names[i+1]
	}
	m["n10"] = ""
	got := chainOf("n0", dialers(m), selections(nil))
	if len(got) != maxChainDepth {
		t.Fatalf("len = %d, want %d: %v", len(got), maxChainDepth, got)
	}
	if got[len(got)-1] != "n0" {
		t.Errorf("last hop must be the member itself: %v", got)
	}
}

func TestOrderGroups(t *testing.T) {
	cands := []groupCandidate{
		{Name: "DIRECT"},                 // 不是 Selector
		{Name: "auto"},                   // url-test，不是 Selector
		{Name: "GLOBAL", Selector: true}, // 排除
		{Name: "秘密", Selector: true, Hidden: true},
		{Name: "Netflix", Selector: true},
		{Name: "PROXY", Selector: true},
		{Name: "Extra B", Selector: true},
		{Name: "Extra A", Selector: true},
		{Name: "front", Selector: true, Front: true}, // 前置组不当出口组
	}
	order := []string{"front", "DIRECT", "REJECT", "node1", "PROXY", "auto", "Netflix", "秘密"}
	got := orderGroups(cands, order)
	want := []string{"PROXY", "Netflix", "Extra A", "Extra B"}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("groups = %v, want %v", got, want)
	}
}

func TestOrderGroupsEmpty(t *testing.T) {
	if got := orderGroups(nil, nil); len(got) != 0 {
		t.Errorf("want no groups, got %v", got)
	}
}

func TestDelayValue(t *testing.T) {
	cases := []struct {
		hasHistory, alive bool
		last              uint16
		want              int
	}{
		{false, true, 0, -1},
		{false, false, 0xffff, -1},
		{true, false, 0xffff, 0},
		{true, true, 0xffff, 0},
		{true, true, 0, 0},
		{true, true, 182, 182},
	}
	for _, c := range cases {
		if got := delayValue(c.hasHistory, c.alive, c.last); got != c.want {
			t.Errorf("delayValue(%v,%v,%d) = %d, want %d", c.hasHistory, c.alive, c.last, got, c.want)
		}
	}
}

func TestGroupJSONShape(t *testing.T) {
	g := []groupJSON{{
		Name: "PROXY", Now: "us lax", TestURL: defaultTestURL,
		Proxies: []proxyJSON{{Name: "us lax", Type: "Shadowsocks", Chain: []string{"ts", "us lax"}, Delay: 182}},
	}}
	b, err := json.Marshal(g)
	if err != nil {
		t.Fatal(err)
	}
	var back []map[string]any
	if err := json.Unmarshal(b, &back); err != nil {
		t.Fatal(err)
	}
	px := back[0]["proxies"].([]any)[0].(map[string]any)
	if back[0]["name"] != "PROXY" || back[0]["now"] != "us lax" || back[0]["testURL"] != defaultTestURL ||
		px["name"] != "us lax" || px["type"] != "Shadowsocks" || px["delay"].(float64) != 182 {
		t.Errorf("unexpected json: %s", b)
	}
}

func TestStateJSONHasExitAndGroupsRev(t *testing.T) {
	var m map[string]any
	if err := json.Unmarshal([]byte(marshal(state{VPN: "running", Exit: "us-lax", GroupsRev: 3})), &m); err != nil {
		t.Fatal(err)
	}
	if m["exit"] != "us-lax" || m["groupsRev"].(float64) != 3 {
		t.Errorf("state json = %v", m)
	}
	// 零值也必须带上这两个字段，Kotlin 侧不靠缺省
	var z map[string]any
	_ = json.Unmarshal([]byte(marshal(state{})), &z)
	if v, ok := z["exit"]; !ok || v != "" {
		t.Errorf("exit missing or non-empty in zero state: %v", z)
	}
	if v, ok := z["groupsRev"]; !ok || v.(float64) != 0 {
		t.Errorf("groupsRev missing in zero state: %v", z)
	}
}

func TestGroupsWhenNotRunning(t *testing.T) {
	if got := Groups(); got != "[]" {
		t.Errorf("Groups() = %q, want []", got)
	}
	if err := SelectProxy("PROXY", "x"); err == nil {
		t.Error("SelectProxy should fail when not running")
	}
	if err := TestGroupDelay(""); err == nil {
		t.Error("TestGroupDelay should fail when not running")
	}
}

func TestRandomSecret(t *testing.T) {
	a, err := randomSecret()
	if err != nil || len(a) != 32 {
		t.Fatalf("secret = %q, err = %v", a, err)
	}
	if b, _ := randomSecret(); a == b {
		t.Error("two secrets must differ")
	}
}

func TestTakeAutoTestFiresOncePerStart(t *testing.T) {
	mu.Lock()
	saved, savedFlag := cur, autoTested
	mu.Unlock()
	defer func() { mu.Lock(); cur, autoTested = saved, savedFlag; mu.Unlock() }()

	set := func(vpn, tailnet string, tested bool) {
		mu.Lock()
		cur = state{VPN: vpn, Tailnet: tailnet}
		autoTested = tested
		mu.Unlock()
	}
	set("starting", "Running", false)
	if _, ok := takeAutoTest(); ok {
		t.Error("must not fire while vpn is still starting")
	}
	set("running", "NeedsLogin", false)
	if _, ok := takeAutoTest(); ok {
		t.Error("must not fire before tailnet is Running")
	}
	set("running", "Running", false)
	gen, ok := takeAutoTest()
	if !ok {
		t.Fatal("must fire when vpn running and tailnet Running")
	}
	if gen != currentGen() {
		t.Errorf("gen = %d, want current testGen %d", gen, currentGen())
	}
	if _, ok := takeAutoTest(); ok {
		t.Error("must fire only once per Start")
	}
}

// resetTestState 清空测速记账并换一代，返回恢复函数。
func resetTestState(t *testing.T) {
	t.Helper()
	mu.Lock()
	savedCur, savedGroups, savedGen := cur, testingGroups, testGen
	cur = state{VPN: "running"}
	testingGroups = map[string]*testRun{}
	testGen++
	mu.Unlock()
	t.Cleanup(func() {
		mu.Lock()
		cur, testingGroups, testGen = savedCur, savedGroups, savedGen
		mu.Unlock()
	})
}

func TestBeginTestJoinsRunningRound(t *testing.T) {
	resetTestState(t)
	r1, started, gen := beginTest("PROXY")
	if !started {
		t.Fatal("first beginTest must start a round")
	}
	r2, started, gen2 := beginTest("PROXY")
	if started || r2 != r1 || gen2 != gen {
		t.Fatalf("second beginTest must join the running round (started=%v same=%v)", started, r2 == r1)
	}
	endTest("PROXY", r1, gen)
	select {
	case <-r2.done:
	default:
		t.Fatal("joined waiter must be released when the round ends")
	}
	if _, started, _ := beginTest("PROXY"); !started {
		t.Fatal("a new round can start after the previous ended")
	}
}

func TestEndTestFromOldGenerationKeepsNewEntry(t *testing.T) {
	resetTestState(t)
	oldRun, _, oldGen := beginTest("PROXY")

	// Start 换了新一代：表被替换，新一轮登记了同名条目
	mu.Lock()
	testingGroups = map[string]*testRun{}
	testGen++
	mu.Unlock()
	newRun, started, _ := beginTest("PROXY")
	if !started {
		t.Fatal("new generation must be able to start its own round")
	}

	endTest("PROXY", oldRun, oldGen) // 旧一轮的残留 goroutine 收尾
	mu.Lock()
	got := testingGroups["PROXY"]
	mu.Unlock()
	if got != newRun {
		t.Fatal("old generation's endTest must not delete the new generation's entry")
	}
	select {
	case <-oldRun.done:
	default:
		t.Fatal("old round's done must still be closed")
	}
}

func TestBumpGroupsIgnoresOldGeneration(t *testing.T) {
	resetTestState(t)
	gen := currentGen()
	bumpGroups(gen, "", false)
	mu.Lock()
	rev := cur.GroupsRev
	testGen++
	mu.Unlock()
	if rev != 1 {
		t.Fatalf("groupsRev = %d, want 1", rev)
	}
	bumpGroups(gen, "late", true) // 旧一代
	mu.Lock()
	defer mu.Unlock()
	if cur.GroupsRev != 1 || cur.Exit != "" {
		t.Fatalf("old generation bump leaked into the new one: rev=%d exit=%q", cur.GroupsRev, cur.Exit)
	}
}

func TestWaitRuns(t *testing.T) {
	done := &testRun{done: make(chan struct{})}
	close(done.done)
	slow := &testRun{done: make(chan struct{})}

	if pending := waitRuns([]*testRun{done}, time.Second); len(pending) != 0 {
		t.Fatalf("finished runs must not be pending: %v", pending)
	}
	pending := waitRuns([]*testRun{done, slow}, 20*time.Millisecond)
	if len(pending) != 1 || pending[0] != slow {
		t.Fatalf("pending = %v, want only the slow run", pending)
	}

	// 等待期间测完的要被放行
	go func() { time.Sleep(10 * time.Millisecond); close(slow.done) }()
	if pending := waitRuns([]*testRun{slow}, time.Second); len(pending) != 0 {
		t.Fatalf("run finishing during the wait must not be pending: %v", pending)
	}
}

func TestTailnetHopAddrs(t *testing.T) {
	got := tailnetHopAddrs([]hopNode{
		{Dialer: "ts", Addr: "front-b:443"},
		{Dialer: "front-a", Addr: "exit:1080"}, // 第二跳，不经 ts
		{Dialer: "ts", Addr: "front-a:8388"},
		{Dialer: "ts", Addr: "front-b:443"}, // 重复
		{Dialer: "ts", Addr: ""},            // 组之类没有地址
		{Dialer: "", Addr: "direct:443"},
	})
	want := []string{"front-a:8388", "front-b:443"}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("tailnetHopAddrs = %v, want %v", got, want)
	}
	if got := tailnetHopAddrs(nil); len(got) != 0 {
		t.Errorf("tailnetHopAddrs(nil) = %v, want empty", got)
	}
}

func TestPickProbes(t *testing.T) {
	now := time.Date(2026, 10, 4, 12, 0, 0, 0, time.UTC)
	url := "http://example.test/204"
	cands := []probeCandidate{
		{Group: "PROXY", Member: "a", URL: url, Last: now.Add(-40 * time.Second)}, // 过期，测
		{Group: "MEDIA", Member: "a", URL: url},                                   // 同一成员与 URL，只测一次
		{Group: "AI", Member: "b", URL: url, Last: now.Add(-10 * time.Second)},    // 刚测过
		{Group: "GAME", Member: "c", URL: url, Testing: true},                     // 整组测速中
		{Group: "EMPTY", Member: "", URL: url},                                    // 没有选中项
		{Group: "NEW", Member: "d", URL: url},                                     // 没测过，测
	}
	names := func(ps []probeCandidate) []string {
		var out []string
		for _, p := range ps {
			out = append(out, p.Group+"/"+p.Member)
		}
		return out
	}
	if got, want := names(pickProbes(cands, false, now)), []string{"PROXY/a", "NEW/d"}; !reflect.DeepEqual(got, want) {
		t.Errorf("pickProbes(force=false) = %v, want %v", got, want)
	}
	if got, want := names(pickProbes(cands, true, now)), []string{"PROXY/a", "AI/b", "NEW/d"}; !reflect.DeepEqual(got, want) {
		t.Errorf("pickProbes(force=true) = %v, want %v", got, want)
	}
}

func TestWithVias(t *testing.T) {
	vias := map[string]string{"tokyo": "relay", "front": "edge"}
	cases := []struct {
		chain, want, relays []string
	}{
		{[]string{"tokyo"}, []string{"relay", "tokyo"}, []string{"relay"}},
		{[]string{"ts", "front", "lax"}, []string{"ts", "edge", "front", "lax"}, []string{"edge"}},
		{[]string{"plain"}, []string{"plain"}, []string{}},
	}
	for _, c := range cases {
		got, relays := withVias(c.chain, vias)
		if !reflect.DeepEqual(got, c.want) || !reflect.DeepEqual(relays, c.relays) {
			t.Errorf("withVias(%v) = %v, %v; want %v, %v", c.chain, got, relays, c.want, c.relays)
		}
	}
	if got, _ := withVias([]string{"a"}, nil); !reflect.DeepEqual(got, []string{"a"}) {
		t.Errorf("nil vias: got %v", got)
	}
}
