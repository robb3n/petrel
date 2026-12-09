package ptcore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"sync"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/component/proxydialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

const (
	defaultTestURL  = "https://www.gstatic.com/generate_204"
	testTimeout     = 5 * time.Second        // 单个节点的测速超时
	testWaitCap     = 6 * time.Second        // TestGroupDelay 阻塞的上限
	warmTotal       = 10 * time.Second       // 自动测速前预热 tailnet 第一跳的总上限，要盖过 wireguard-go 5 秒的握手重发
	warmAttempt     = 2 * time.Second        // 预热时单次拨号的超时
	warmRetryGap    = 200 * time.Millisecond // 预热拨号失败后到下一次的间隔
	warmSettle      = 3 * time.Second        // 首次连上之后继续拨号保持流量的时长，等两个方向的路径都换到直连
	warmSettleGap   = 300 * time.Millisecond // 稳定期内两次拨号的间隔
	warmFastDial    = 300 * time.Millisecond // 第一次拨号就在这么短的时间内连上，说明通路本来就是热的，不走稳定期
	probeFresh      = 25 * time.Second       // ProbeSelected 跳过这么久之内测过的节点；略短于界面 30 秒的探测周期
	maxChainDepth   = 8
	globalGroupName = "GLOBAL"
)

// 锁纪律同 core.go：下面所有调 mihomo 的函数都不持有 mu；只在锁内读写状态变量。

type proxyJSON struct {
	Name  string   `json:"name"`
	Type  string   `json:"type"`
	Chain []string `json:"chain"`
	// Relays 是 Chain 里由 petrel-via 标注出来的中转（不是 mihomo 节点）
	Relays []string `json:"relays"`
	Delay  int      `json:"delay"` // -1 没测过，0 失败 / 超时，其余为毫秒
	// Addr 是节点的服务器地址（host:port），组、DIRECT 等没有地址的为空串。Kotlin 用「名字 + 地址」给记下的出口 IP 作键
	Addr string `json:"addr"`
	// Front 是链路经过的前置组（见 frontGroupSet），没有为空串。Kotlin 按它找 Fronts() 里的那一组，给前置一站挂切换钮
	Front string `json:"front"`
}

type groupJSON struct {
	Name    string      `json:"name"`
	Now     string      `json:"now"`
	TestURL string      `json:"testURL"`
	Proxies []proxyJSON `json:"proxies"`
}

// frontGroupJSON 是一个前置组（docs/spec/front-picker.md）：连接页前置那一站、节点页链路底座的前置一行点开的弹层按它画。
type frontGroupJSON struct {
	Name string `json:"name"`
	Type string `json:"type"` // Selector / URLTest / Fallback
	// Auto 是「自动」那一项：select 里唯一的 url-test / fallback 组；前置组自己是 url-test / fallback 时就是它自己；没有时为空串
	Auto     string `json:"auto"`
	AutoType string `json:"autoType"`
	// Selectable：能在界面上切（select 组，且除了 Auto 还有别的成员）。只读的前置组只给看在用哪条
	Selectable bool `json:"selectable"`
	// Now 是 select 当前选中的成员（Auto 或某条前置）；只读时为空串
	Now string `json:"now"`
	// Use 是一路选中到底、正在用的那条
	Use     string      `json:"use"`
	TestURL string      `json:"testURL"`
	Proxies []proxyJSON `json:"proxies"` // 候选：select 的成员去掉 Auto；只读时是自动组的成员
}

// groupCandidate 是 tunnel.Proxies() 里一个代理的筛选所需信息，纯数据，便于单测。
type groupCandidate struct {
	Name     string
	Selector bool // Type() == C.Selector 且 adapter 实现了 outboundgroup.ProxyGroup
	Hidden   bool
	Front    bool // 前置组（frontGroupSet）：在前置弹层里切，不当出口组列出
}

// orderGroups 筛出可手动切换的组并排序：Selector、非 hidden、非 GLOBAL、不是前置组；
// 顺序跟随 GLOBAL 组成员的顺序（即配置文件里 proxy-groups 的顺序），不在其中的排最后并按名字排序。
func orderGroups(cands []groupCandidate, globalOrder []string) []string {
	index := make(map[string]int, len(globalOrder))
	for i, n := range globalOrder {
		if _, dup := index[n]; !dup {
			index[n] = i
		}
	}
	var names []string
	for _, c := range cands {
		if !c.Selector || c.Hidden || c.Front || c.Name == globalGroupName {
			continue
		}
		names = append(names, c.Name)
	}
	sort.SliceStable(names, func(i, j int) bool {
		ii, iok := index[names[i]]
		jj, jok := index[names[j]]
		switch {
		case iok && jok:
			return ii < jj
		case iok != jok:
			return iok
		default:
			return names[i] < names[j]
		}
	})
	return names
}

// chainOf 从成员出发，沿 dialer-proxy 逐级找上一跳，返回「第一跳 → … → 成员自己」。
// dialerOf(name) 返回 name 的 dialer-proxy（没有则空串）；第二个返回值表示 name 是否是已知节点。
// dialer-proxy 指向代理组时穿过去：换成组当前选中的成员（selectedOf，没有唯一选中项时为空串），
// 再从那个成员继续往前找。否则前置组选中 ts 时链里看不到 ts，仅代理模式下认不出这个节点用不了。
// 落到了选中项上的组不留在链里：实际的一跳是那个成员，组名留着会被界面当成一站一站的前置（docs/spec/front-picker.md）。
// 没有唯一选中项的组（负载均衡）留在链里。成员自己是组时不往里走：它在界面上就是一个可选项。
// 遇到环或引用了不存在的名字就截断，总长度上限 maxChainDepth。
func chainOf(name string, dialerOf func(string) (string, bool), selectedOf func(string) string) []string {
	rev := []string{name}
	seen := map[string]bool{name: true}
	cur := name
	push := func(n string) bool {
		if n == "" || seen[n] || len(rev) >= maxChainDepth {
			return false
		}
		if _, known := dialerOf(n); !known {
			return false
		}
		rev = append(rev, n)
		seen[n] = true
		cur = n
		return true
	}
	for {
		d, ok := dialerOf(cur)
		if !ok || !push(d) {
			break
		}
		for push(selectedOf(cur)) { // 组里选中的还是组时一路往下；组本身从链里拿掉
			rev = append(rev[:len(rev)-2], cur)
		}
	}
	for i, j := 0, len(rev)-1; i < j; i, j = i+1, j-1 {
		rev[i], rev[j] = rev[j], rev[i]
	}
	return rev
}

// frontGroupOf 沿 dialer-proxy 往前找成员 name 经过的前置组：遇到的第一个组在 fronts 里就是它，不在（负载均衡等）就没有。
// 成员自己是组、途中没有组、遇到环或不存在的名字时为空串。
func frontGroupOf(name string, dialerOf func(string) (string, bool), isGroup func(string) bool, fronts map[string]bool) string {
	seen := map[string]bool{name: true}
	cur := name
	for i := 0; i < maxChainDepth; i++ {
		d, ok := dialerOf(cur)
		if !ok || d == "" || seen[d] {
			return ""
		}
		if fronts[d] {
			return d
		}
		if _, known := dialerOf(d); !known || isGroup(d) {
			return ""
		}
		seen[d] = true
		cur = d
	}
	return ""
}

// resolveSelected 从组出发沿选中项一路走到不是组的那一个；name 本身不是组时就是它自己。
func resolveSelected(name string, selectedOf func(string) string) string {
	seen := map[string]bool{name: true}
	for i := 0; i < maxChainDepth; i++ {
		s := selectedOf(name)
		if s == "" || seen[s] {
			break
		}
		seen[s] = true
		name = s
	}
	return name
}

// withVias 把中转标注插进链路：每一跳如果有 petrel-via，就在它前面加上中转名。返回新链路与其中的中转名。
func withVias(chain []string, vias map[string]string) (out []string, relays []string) {
	relays = []string{}
	for _, n := range chain {
		if v := vias[n]; v != "" {
			out = append(out, v)
			relays = append(relays, v)
		}
		out = append(out, n)
	}
	return out, relays
}

// delayValue 把 mihomo 的测速记录折成界面用的数值。
func delayValue(hasHistory, alive bool, last uint16) int {
	switch {
	case !hasHistory:
		return -1
	case !alive || last == 0 || last == 0xffff:
		return 0
	default:
		return int(last)
	}
}

// hopNode 是一个节点的 dialer-proxy 与服务器地址，纯数据，便于单测。
type hopNode struct {
	Dialer string
	Addr   string
}

// tailnetHopAddrs 挑出直接以 ts 为 dialer-proxy 的节点的服务器地址（去重、排序），即 tailnet 里的第一跳。
func tailnetHopAddrs(nodes []hopNode) []string {
	seen := map[string]bool{}
	var addrs []string
	for _, n := range nodes {
		if n.Dialer != tsProxyName || n.Addr == "" || seen[n.Addr] {
			continue
		}
		seen[n.Addr] = true
		addrs = append(addrs, n.Addr)
	}
	sort.Strings(addrs)
	return addrs
}

// probeCandidate 是一个组当前选中项的探测所需信息，纯数据，便于单测。
type probeCandidate struct {
	Group   string
	Member  string
	URL     string
	Testing bool      // 组里正有一轮整组测速
	Last    time.Time // 该成员对 URL 最近一次测速的时间，没测过为零值
}

// pickProbes 挑出要探测的组当前选中项：整组测速进行中的组跳过（结果马上会有）；
// force 为 false 时跳过 probeFresh 之内测过的；同一成员与 URL 只测一次。
func pickProbes(cands []probeCandidate, force bool, now time.Time) []probeCandidate {
	seen := map[[2]string]bool{}
	var out []probeCandidate
	for _, c := range cands {
		key := [2]string{c.Member, c.URL}
		if c.Member == "" || c.Testing || seen[key] {
			continue
		}
		if !force && !c.Last.IsZero() && now.Sub(c.Last) < probeFresh {
			continue
		}
		seen[key] = true
		out = append(out, c)
	}
	return out
}

// ---- 以下是 mihomo 适配层 ----

// running 在锁内读状态，锁外使用。
func running() bool {
	mu.Lock()
	defer mu.Unlock()
	return active && cur.VPN == "running"
}

func selectorGroup(p C.Proxy) (outboundgroup.ProxyGroup, bool) {
	if p == nil || p.Type() != C.Selector {
		return nil, false
	}
	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	return g, ok
}

// frontGroupSet 返回前置组：被节点的 dialer-proxy 引用，又不是别的组（GLOBAL 除外）的成员、也不是规则目标的
// select / url-test / fallback 组。它们只在链路里当前置：不当出口组列出，在前置弹层里切（docs/spec/front-picker.md）。
// 同时被规则或别的组用到的组照旧是出口组，免得像 PROXY 这样的主组因为某个节点 dialer-proxy 指向它就从列表里消失。
func frontGroupSet(all map[string]C.Proxy) map[string]bool {
	refs := map[string]bool{}
	addRef := func(p C.Proxy) {
		if d := p.ProxyInfo().DialerProxy; d != "" {
			refs[d] = true
		}
	}
	for _, p := range all {
		addRef(p)
	}
	for _, pd := range tunnel.Providers() {
		for _, p := range pd.Proxies() {
			addRef(p)
		}
	}
	if len(refs) == 0 {
		return nil
	}
	used := map[string]bool{}
	for name, p := range all {
		if name == globalGroupName {
			continue
		}
		if g, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			for _, m := range g.Proxies() {
				used[m.Name()] = true
			}
		}
	}
	for _, r := range tunnel.Rules() {
		used[r.Adapter()] = true
	}
	out := map[string]bool{}
	for name := range refs {
		p, ok := all[name]
		if !ok || used[name] {
			continue
		}
		if _, ok := p.Adapter().(outboundgroup.ProxyGroup); !ok {
			continue
		}
		switch p.Type() {
		case C.Selector, C.URLTest, C.Fallback:
			out[name] = true
		}
	}
	return out
}

func isGroupLookup(all map[string]C.Proxy) func(string) bool {
	return func(name string) bool {
		p, ok := all[name]
		if !ok {
			return false
		}
		_, g := p.Adapter().(outboundgroup.ProxyGroup)
		return g
	}
}

// groupNames 返回按配置顺序排好的可手动切换组名（不含前置组）。
func groupNames(all map[string]C.Proxy) []string {
	fronts := frontGroupSet(all)
	var cands []groupCandidate
	for name, p := range all {
		g, ok := selectorGroup(p)
		cands = append(cands, groupCandidate{Name: name, Selector: ok, Hidden: ok && g.Hidden(), Front: fronts[name]})
	}
	var order []string
	if g, ok := all[globalGroupName]; ok {
		if pg, ok := g.Adapter().(outboundgroup.ProxyGroup); ok {
			for _, m := range pg.Proxies() {
				order = append(order, m.Name())
			}
		}
	}
	return orderGroups(cands, order)
}

func dialerLookup(all map[string]C.Proxy) func(string) (string, bool) {
	return func(name string) (string, bool) {
		p, ok := all[name]
		if !ok {
			return "", false
		}
		return p.ProxyInfo().DialerProxy, true
	}
}

// selectedLookup 返回组当前选中的成员名：select / url-test / fallback 有唯一选中项，其余（负载均衡、普通节点）为空串。
func selectedLookup(all map[string]C.Proxy) func(string) string {
	return func(name string) string {
		p, ok := all[name]
		if !ok {
			return ""
		}
		g, ok := p.Adapter().(outboundgroup.ProxyGroup)
		if !ok {
			return ""
		}
		switch p.Type() {
		case C.Selector, C.URLTest, C.Fallback:
			return g.Now()
		}
		return ""
	}
}

func groupTestURL(g C.Proxy) string {
	raw, err := g.Adapter().MarshalJSON()
	if err == nil {
		var m struct {
			TestURL string `json:"testUrl"`
		}
		if json.Unmarshal(raw, &m) == nil && m.TestURL != "" {
			return m.TestURL
		}
	}
	return defaultTestURL
}

func memberDelay(p C.Proxy, url string) int {
	st, ok := p.ExtraDelayHistories()[url]
	if !ok || len(st.History) == 0 {
		return -1
	}
	return delayValue(true, p.AliveForTestUrl(url), p.LastDelayForTestUrl(url))
}

func currentVias() map[string]string {
	mu.Lock()
	defer mu.Unlock()
	return vias // Start 整份替换、不原地改，锁外只读是安全的
}

// proxyLookups 是一次快照里推链路要用的查表，免得每个成员重算前置组。
type proxyLookups struct {
	dialerOf   func(string) (string, bool)
	selectedOf func(string) string
	isGroup    func(string) bool
	fronts     map[string]bool
	vias       map[string]string
}

func newProxyLookups(all map[string]C.Proxy, vias map[string]string) proxyLookups {
	return proxyLookups{dialerLookup(all), selectedLookup(all), isGroupLookup(all), frontGroupSet(all), vias}
}

func (l proxyLookups) entry(m C.Proxy, url string) proxyJSON {
	leaf := resolveSelected(m.Name(), l.selectedOf)
	chain, relays := withVias(chainOf(leaf, l.dialerOf, l.selectedOf), l.vias)
	return proxyJSON{
		Name:   m.Name(),
		Type:   m.Type().String(),
		Chain:  chain,
		Relays: relays,
		Delay:  memberDelay(m, url),
		Addr:   m.Addr(),
		Front:  frontGroupOf(leaf, l.dialerOf, l.isGroup, l.fronts),
	}
}

func snapshotGroups() []groupJSON {
	all := tunnel.Proxies()
	l := newProxyLookups(all, currentVias())
	out := []groupJSON{}
	for _, name := range groupNames(all) {
		p := all[name]
		g, _ := selectorGroup(p)
		url := groupTestURL(p)
		gj := groupJSON{Name: name, Now: g.Now(), TestURL: url, Proxies: []proxyJSON{}}
		for _, m := range g.Proxies() {
			gj.Proxies = append(gj.Proxies, l.entry(m, url))
		}
		out = append(out, gj)
	}
	return out
}

func isAutoGroup(p C.Proxy) bool {
	if _, ok := p.Adapter().(outboundgroup.ProxyGroup); !ok {
		return false
	}
	t := p.Type()
	return t == C.URLTest || t == C.Fallback
}

// frontCandidates 返回前置组的候选与「自动」那一项：
// select 里恰好有一个 url-test / fallback 成员时它是 auto，候选是其余成员；select 只包了一个自动组时候选取自动组的成员（只读）；
// 前置组自己是 url-test / fallback 时 auto 是它自己，候选是它的成员（只读，切换交给 mihomo）。
func frontCandidates(p C.Proxy) (cands []C.Proxy, auto C.Proxy, selectable bool) {
	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		return nil, nil, false
	}
	members := g.Proxies()
	if isAutoGroup(p) {
		return members, p, false
	}
	if p.Type() != C.Selector {
		return nil, nil, false
	}
	for _, m := range members {
		if isAutoGroup(m) {
			if auto != nil {
				auto = nil // 不止一个自动组：没有「自动」那一项，都当普通候选
				break
			}
			auto = m
		}
	}
	for _, m := range members {
		if auto == nil || m.Name() != auto.Name() {
			cands = append(cands, m)
		}
	}
	if len(cands) > 0 {
		return cands, auto, true
	}
	if auto != nil {
		ag, _ := auto.Adapter().(outboundgroup.ProxyGroup)
		return ag.Proxies(), auto, false
	}
	return nil, nil, false
}

func snapshotFronts(all map[string]C.Proxy, vias map[string]string) []frontGroupJSON {
	l := newProxyLookups(all, vias)
	names := make([]string, 0, len(l.fronts))
	for n := range l.fronts {
		names = append(names, n)
	}
	sort.Strings(names)
	out := []frontGroupJSON{}
	for _, name := range names {
		p := all[name]
		cands, auto, selectable := frontCandidates(p)
		url := groupTestURL(p)
		fj := frontGroupJSON{Name: name, Type: p.Type().String(), Selectable: selectable, Use: resolveSelected(name, l.selectedOf), Proxies: []proxyJSON{}}
		if auto != nil {
			fj.Auto, fj.AutoType = auto.Name(), auto.Type().String()
			url = groupTestURL(auto) // 候选的读数取自动组自己的测速
		}
		if selectable {
			fj.Now = l.selectedOf(name)
		}
		fj.TestURL = url
		for _, m := range cands {
			fj.Proxies = append(fj.Proxies, l.entry(m, url))
		}
		out = append(out, fj)
	}
	return out
}

// Fronts 返回前置组（JSON 数组，docs/spec/front-picker.md）；VPN 未运行时返回 "[]"。切换用 SelectProxy(前置组名, 候选名或 auto)。
func Fronts() string {
	if !running() {
		return "[]"
	}
	b, err := json.Marshal(snapshotFronts(tunnel.Proxies(), currentVias()))
	if err != nil {
		return "[]"
	}
	return string(b)
}

// currentExit 返回第一个可切换组当前选中的节点名，没有组时为空串。
func currentExit() string {
	all := tunnel.Proxies()
	names := groupNames(all)
	if len(names) == 0 {
		return ""
	}
	g, _ := selectorGroup(all[names[0]])
	return g.Now()
}

// Groups 返回所有可手动切换的组（JSON）；VPN 未运行时返回 "[]"。
func Groups() string {
	if !running() {
		return "[]"
	}
	b, err := json.Marshal(snapshotGroups())
	if err != nil {
		return "[]"
	}
	return string(b)
}

// bumpGroups 在锁外算好 exit 后进锁赋值，出锁后 publish。
// gen 是发起这次操作时的 testGen：之后又 Start 过（换了一代）就什么都不做，旧一轮的残留不能动新一轮的 groupsRev / exit。
func bumpGroups(gen int, exit string, updateExit bool) {
	mu.Lock()
	if gen != testGen {
		mu.Unlock()
		return
	}
	if updateExit {
		cur.Exit = exit
	}
	cur.GroupsRev++
	mu.Unlock()
	publish()
}

func currentGen() int {
	mu.Lock()
	defer mu.Unlock()
	return testGen
}

// SelectProxy 切换组的选中项：Set → cachefile 持久化 → 断开链路经过该组的现有连接 → exit/groupsRev 更新并 publish。
func SelectProxy(group string, name string) error {
	lifecycleMu.Lock()
	defer lifecycleMu.Unlock()
	if !running() {
		return errors.New("not running")
	}
	gen := currentGen()
	all := tunnel.Proxies()
	p, ok := all[group]
	if !ok {
		return fmt.Errorf("group %q not found", group)
	}
	if _, ok := selectorGroup(p); !ok {
		return fmt.Errorf("%q is not a selector group", group)
	}
	sel, ok := p.Adapter().(outboundgroup.SelectAble)
	if !ok {
		return fmt.Errorf("%q is not a selector group", group)
	}
	if err := sel.Set(name); err != nil {
		return fmt.Errorf("select %q in %q: %w", name, group, err)
	}
	cachefile.Cache().SetSelected(group, name)
	closed := closeConnectionsThrough(group)
	// Close old upstream transports first, then clear real DNS answers. Keep the
	// fake-IP mapping: apps can still be holding those synthetic addresses.
	clearDNSCache()
	if activeDNSRoutes != nil {
		activeDNSRoutes.reconcile(tunnel.Proxies(), statistic.DefaultManager, clearDNSCache)
	}
	// 组名、节点名是配置内容，不进日志；前置组只记「切了前置」
	what := "select"
	if frontGroupSet(all)[group] {
		what = "select front"
	}
	logf("info", "%s: closed %d connections", what, closed)

	bumpGroups(gen, currentExit(), true)
	return nil
}

func clearDNSCache() {
	// Do this synchronously, so successful selection means the cache is cleared.
	if resolver.DefaultResolver != nil {
		resolver.DefaultResolver.ClearCache()
	}
	resolver.SystemResolver.ClearCache()
}

// closeConnectionsThrough 断开链路里含该组名的现有连接，让切换立刻生效。
func closeConnectionsThrough(group string) int {
	n := 0
	statistic.DefaultManager.Range(func(t statistic.Tracker) bool {
		for _, hop := range t.Info().Chain {
			if hop == group {
				_ = t.Close()
				n++
				break
			}
		}
		return true
	})
	return n
}

// warmTailnetHops 经 ts 向每个 tailnet 第一跳反复发起 TCP 连接，直到连上（连上即关）或总时长到 warmTotal，各地址并发。
// tsnet 报 Running 时到对端的 WireGuard 还没握手，有时连 netmap 都还是缓存的旧的。首个握手包只能经对端的 home DERP 送出：
// 那条 DERP 连接还没建好时要排队（从国内连海外 DERP 要一两秒），被丢了就要等 wireguard-go 的 5 秒重发。
// 不预热的话，这几秒整个算进第一轮测速，延迟虚高（docs/lessons/network-change.md「首轮测速」）。
// 单次拨号限 warmAttempt：握手卡住时 SYN 只是排在后面，换一次新拨号不会更慢，握手一好立即能连上。
// 首次连上后再拨 warmSettle：实测本机刚换到直连的头一秒内测速仍会整体多出一秒多（单次拨号耗时看不出来），
// 推测是对端回程还在中继；tailscale 只在有流量时做路径升级，所以这段时间持续拨号而不是干等。
// 第一次拨号就在 warmFastDial 内连上时通路本来就是热的（热通路实测 40 到 90 ms），跳过稳定期，免得手动刷新白等三秒。
// 失败不影响后续测速，只记数量；日志里不带地址（属于配置内容）。
func warmTailnetHops() {
	if currentMode() == ModeProxy {
		return // ts 是占位节点，拨了也只是立即失败
	}
	all := tunnel.Proxies()
	ts, ok := all[tsProxyName]
	if !ok {
		return
	}
	nodes := make([]hopNode, 0, len(all))
	for _, p := range all {
		nodes = append(nodes, hopNode{Dialer: p.ProxyInfo().DialerProxy, Addr: p.Addr()})
	}
	addrs := tailnetHopAddrs(nodes)
	if len(addrs) == 0 {
		return
	}

	start := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), warmTotal)
	defer cancel()
	d := proxydialer.New(ts, false) // 与 mihomo 处理 dialer-proxy 时同一条路径
	var wg sync.WaitGroup
	var failed, attempts atomic.Int32
	settleDials := func(addr string) {
		end := time.Now().Add(warmSettle)
		for time.Now().Before(end) && sleepCtx(ctx, warmSettleGap) {
			attempts.Add(1)
			actx, acancel := context.WithTimeout(ctx, warmAttempt)
			if c, err := d.DialContext(actx, "tcp", addr); err == nil {
				_ = c.Close()
			}
			acancel()
		}
	}
	for _, addr := range addrs {
		wg.Add(1)
		go func(addr string) {
			defer wg.Done()
			for first := true; ; first = false {
				attempts.Add(1)
				t0 := time.Now()
				actx, acancel := context.WithTimeout(ctx, warmAttempt)
				c, err := d.DialContext(actx, "tcp", addr)
				acancel()
				if err == nil {
					_ = c.Close()
					if !first || time.Since(t0) > warmFastDial {
						settleDials(addr)
					}
					return
				}
				// 立即失败（例如对端拒绝）时稍等再试，别空转
				if !sleepCtx(ctx, warmRetryGap) {
					failed.Add(1)
					return
				}
			}
		}(addr)
	}
	wg.Wait()
	logf("info", "warm tailnet hops: %d/%d connected in %d ms (%d dials)",
		len(addrs)-int(failed.Load()), len(addrs), time.Since(start).Milliseconds(), attempts.Load())
}

func groupTesting(group string) bool {
	mu.Lock()
	defer mu.Unlock()
	return testingGroups[group] != nil
}

func lastTested(p C.Proxy, url string) time.Time {
	st, ok := p.ExtraDelayHistories()[url]
	if !ok || len(st.History) == 0 {
		return time.Time{}
	}
	return st.History[len(st.History)-1].Time
}

// ProbeSelected 测各可切换组当前选中的节点（不测其余成员），测完 groupsRev+1 并 publish，让界面上的出口延迟保持新鲜。
// force 为 false 时跳过 probeFresh 之内测过的节点，所以界面周期调用、刚测过整组、回到前台时重复调用都不浪费；
// 切网后传 true。整组测速进行中的组不测。VPN 未运行时返回错误。
func ProbeSelected(force bool) error {
	_, err := probeSelected(force, "")
	return err
}

// 体检指定主组时，本轮必测该组，直接返回这次请求的结果，避免把旧测速当作当前路径的证据。
func probeSelected(force bool, requiredGroup string) (*checkJSON, error) {
	if !running() {
		return nil, errors.New("not running")
	}
	gen := currentGen()
	all := tunnel.Proxies()
	members := map[string]C.Proxy{}
	var cands []probeCandidate
	for _, name := range groupNames(all) {
		g, _ := selectorGroup(all[name])
		url := groupTestURL(all[name])
		now := g.Now()
		for _, m := range g.Proxies() {
			if m.Name() == now {
				members[now] = m
				candidate := probeCandidate{
					Group: name, Member: now, URL: url, Testing: groupTesting(name), Last: lastTested(m, url),
				}
				if name == requiredGroup {
					candidate.Last, candidate.Testing = time.Time{}, false
				}
				cands = append(cands, candidate)
				break
			}
		}
	}
	picks := pickProbes(cands, force, time.Now())
	if len(picks) == 0 {
		return nil, nil
	}

	var result *checkJSON
	var wg sync.WaitGroup
	for _, c := range picks {
		wg.Add(1)
		go func(m C.Proxy, url string) {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), testTimeout)
			defer cancel()
			ms, err := m.URLTest(ctx, url, nil)
			if c.Group == requiredGroup {
				result = &checkJSON{OK: err == nil && ms > 0, MS: int(ms)}
				if !result.OK {
					result.Err = errTimeout
				}
			}
		}(members[c.Member], c.URL)
	}
	wg.Wait()
	bumpGroups(gen, "", false)
	logf("debug", "probe selected: %d node(s), force=%v", len(picks), force)
	return result, nil
}

// Refresh 是首页的刷新：预热 tailnet 第一跳，再测所有组的延迟（同 TestGroupDelay("")），阻塞到测完；
// 之后在后台强制跑一轮链路体检（不等它：界面上体检有自己的「体检中」）。
// tailnet 节点列表由 Kotlin 侧随后重新拉。VPN 未运行时返回错误。
func Refresh() error {
	if !running() {
		return errors.New("not running")
	}
	warmTailnetHops()
	err := TestGroupDelay("")
	go func() {
		if err := CheckHealth(true); err != nil {
			logf("warn", "health check after refresh: %v", err)
		}
	}()
	return err
}

// testRun 是某个组的一轮测速；done 在测完（不论成败）时关闭。
type testRun struct{ done chan struct{} }

// testingGroups 记录正在测速的组，由 mu 保护；每次 Start 换一张新表并让 testGen 加 1。
var testingGroups = map[string]*testRun{}

// beginTest 登记一轮测速。组里已经有一轮在跑时 started 为 false，返回那一轮，调用方等它即可。
func beginTest(group string) (run *testRun, started bool, gen int) {
	mu.Lock()
	defer mu.Unlock()
	if r := testingGroups[group]; r != nil {
		return r, false, testGen
	}
	r := &testRun{done: make(chan struct{})}
	testingGroups[group] = r
	return r, true, testGen
}

// endTest 结束一轮：只在表还是同一代时才删条目（Start 换表之后，旧一轮不能删新一轮的同名条目），done 一律关闭。
func endTest(group string, run *testRun, gen int) {
	mu.Lock()
	if gen == testGen && testingGroups[group] == run {
		delete(testingGroups, group)
	}
	mu.Unlock()
	close(run.done)
}

// waitRuns 等 runs 全部测完，最多 wait；返回没等到的那些。
func waitRuns(runs []*testRun, wait time.Duration) (pending []*testRun) {
	deadline := time.NewTimer(wait)
	defer deadline.Stop()
	for i, r := range runs {
		select {
		case <-r.done:
		case <-deadline.C:
			for _, rest := range runs[i:] {
				select {
				case <-rest.done:
				default:
					pending = append(pending, rest)
				}
			}
			return pending
		}
	}
	return nil
}

// TestGroupDelay 对组内所有成员并发测速，阻塞到测完（上限 6 秒），然后 groupsRev+1 并 publish。
// 组里已经有一轮在测（例如自动测速进行中）时不重复发起，而是等那一轮测完，所以「测速中…」不会提前结束。
// 超过上限还没测完的组，在它们测完时再 groupsRev+1 一次。group 为空串表示测所有组（并发）。
func TestGroupDelay(group string) error {
	if !running() {
		return errors.New("not running")
	}
	all := tunnel.Proxies()
	var targets []string
	if group == "" {
		targets = groupNames(all)
	} else {
		if _, ok := selectorGroup(all[group]); !ok {
			return fmt.Errorf("group %q not found", group)
		}
		targets = []string{group}
	}

	runs := make([]*testRun, 0, len(targets))
	gen := currentGen()
	for _, name := range targets {
		run, started, g := beginTest(name)
		runs = append(runs, run)
		if !started {
			continue
		}
		pg, _ := selectorGroup(all[name])
		url := groupTestURL(all[name])
		go func(name string, pg outboundgroup.ProxyGroup, url string) {
			defer endTest(name, run, g)
			ctx, cancel := context.WithTimeout(context.Background(), testTimeout)
			defer cancel()
			// 全部失败时 URLTest 返回错误，失败本身已记进各成员的历史（界面显示「超时」），这里不当错误
			_, _ = pg.URLTest(ctx, url, nil)
		}(name, pg, url)
	}

	pending := waitRuns(runs, testWaitCap)
	if len(pending) > 0 {
		logf("warn", "test delay: still running after %s, giving up waiting", testWaitCap)
		go func() {
			for _, r := range pending {
				<-r.done
			}
			bumpGroups(gen, "", false)
		}()
	}
	bumpGroups(gen, "", false)
	logf("info", "test delay: done (%d groups)", len(targets))
	return nil
}
