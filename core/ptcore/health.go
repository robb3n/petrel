package ptcore

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/proxydialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/listener/inner"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
	"github.com/metacubex/tailscale/ipn"
)

// 链路体检：照 keystone 顶栏代理弹层的三项（国内访问 / 代理线路 / 海外访问），另加 tailnet 第一跳、前置逐跳与直连基线。
// 规格见 docs/spec/health-check.md。
//
// 国内、海外两项要走「真实路径」：本 App 被排除在 VPN 之外，自己发的请求不进 TUN，
// 所以用 mihomo 的 inner 连接（listener/inner）把请求当成新连接交给规则引擎，和 TUN 进来的流量走同一套分流。
// 代理线路沿用选中节点的 URL 测速（ProbeSelected），直连基线固定经 DIRECT。
//
// 体检的目标、走的链、结果都不进日志（AGENTS.md 硬边界：连接目标等于浏览记录，节点名等于配置内容）。

const (
	domesticURL   = "https://www.baidu.com/"
	domesticCode  = http.StatusOK
	overseasURL   = "https://www.google.com/generate_204"
	overseasCode  = http.StatusNoContent
	healthTimeout = 5 * time.Second
	// healthFresh：非强制的体检跳过这么久之内测过的一轮；略短于界面 30 秒的周期
	healthFresh = 25 * time.Second
	// healthKeep：每项保留的最近样本数（界面的「成功 n/5 · 中位」与五根小条）
	healthKeep = 5
	// trackerPoll：等 inner 连接出现在连接表里的轮询间隔（为了读出它命中的规则与链）
	trackerPoll = 50 * time.Millisecond
)

// 体检失败的种类：界面上一律写「不通」，详情页按种类写「超时 / 返回 403 / 连不上」。
const (
	errTimeout = "timeout"
	errStatus  = "status"
	errDial    = "dial"
)

type sample struct {
	OK bool `json:"ok"`
	MS int  `json:"ms"`
}

// checkJSON 是一项体检的本轮结果与最近样本。
type checkJSON struct {
	OK   bool   `json:"ok"`
	MS   int    `json:"ms"` // 本轮耗时，失败时为 0
	Code int    `json:"code,omitempty"`
	Err  string `json:"err,omitempty"` // errTimeout / errStatus / errDial
	// Rule、Payload、Chain 是这次请求在 mihomo 连接表里的记录（只有经规则引擎的两项有）。
	// Chain 已经从外到里排好：组在前、实际节点在后
	Rule    string   `json:"rule,omitempty"`
	Payload string   `json:"payload,omitempty"`
	Chain   []string `json:"chain,omitempty"`
	Hist    []sample `json:"hist"`
}

// tailnetHopJSON：到前置所在 tailnet 节点的那一跳。MS 是经 ts 建 TCP 连接的耗时（约一个往返）。
type tailnetHopJSON struct {
	checkJSON
	ViaExit bool   `json:"viaExit,omitempty"`
	Peer    string `json:"peer"`  // 前置所在的 tailnet 节点名；找不到时是前置服务器地址的主机名
	Path    string `json:"path"`  // pathDirect / pathRelay / pathPeerRelay / pathIdle / pathOffline；找不到对端时为空
	Relay   string `json:"relay"` // DERP 区域，只有 pathRelay 时有
}

// frontJSON：当前出口链路上一个前置节点自己的测速（同组的测速 URL）。
type frontJSON struct {
	ViaExit bool   `json:"viaExit,omitempty"`
	Name    string `json:"name"`
	OK      bool   `json:"ok"`
	MS      int    `json:"ms"`
}

type healthJSON struct {
	Checking bool            `json:"checking"`
	At       int64           `json:"at"` // 最近一轮测完的时刻（Unix 毫秒），没测过为 0
	Domestic *checkJSON      `json:"domestic,omitempty"`
	Proxy    *checkJSON      `json:"proxy,omitempty"`
	Overseas *checkJSON      `json:"overseas,omitempty"`
	Tailnet  *tailnetHopJSON `json:"tailnet,omitempty"`
	Baseline *checkJSON      `json:"baseline,omitempty"`
	Fronts   []frontJSON     `json:"fronts"`
}

// 体检状态，由 mu 保护（锁纪律同 core.go：持有 mu 时不调 tsnet / mihomo / Host）。每次 Start 复位。
var (
	health        = healthJSON{Fronts: []frontJSON{}}
	healthHist    = map[string][]sample{}
	healthBusy    bool
	healthPending bool // 一轮进行中又来了强制请求（切网、复查）：这一轮测完再测一轮
	healthLastAt  time.Time
)

// resetHealthLocked 在 Start 与 teardown 时调用（持有 mu）：上一段的体检结果、历史与进行中的标记都不留。
func resetHealthLocked() {
	health = healthJSON{Fronts: []frontJSON{}}
	healthHist = map[string][]sample{}
	healthBusy = false
	healthPending = false
	healthLastAt = time.Time{}
}

// healthApplies：这个模式、这个 tailnet 状态下体检有没有意义。仅 tailnet 没有代理；tailnet + 代理要等 tailnet Running，
// 否则经 ts 的出口必然全挂，结果只会误报（待登录另有专门的状态）。
func healthApplies(mode, tailnet string) bool {
	switch mode {
	case ModeProxy:
		return true
	case ModeBoth:
		return tailnet == ipn.Running.String()
	}
	return false
}

// healthDue：非强制的体检在 healthFresh 之内测过就跳过。
func healthDue(force bool, last time.Time, now time.Time) bool {
	return force || last.IsZero() || now.Sub(last) >= healthFresh
}

// pushSample 把本轮结果加进历史，只留最近 healthKeep 个，返回新的历史（拷贝，可以放进 JSON）。
func pushSample(hist map[string][]sample, key string, s sample) []sample {
	h := append(append([]sample{}, hist[key]...), s)
	if len(h) > healthKeep {
		h = h[len(h)-healthKeep:]
	}
	hist[key] = h
	return append([]sample{}, h...)
}

// classifyErr 把 HTTP / 拨号错误折成 errTimeout 或 errDial。错误原文可能带地址，不往外给。
func classifyErr(err error) string {
	var ne net.Error
	if errors.Is(err, context.DeadlineExceeded) || (errors.As(err, &ne) && ne.Timeout()) {
		return errTimeout
	}
	return errDial
}

// reversedChain 把 mihomo 记的链（实际节点在前、外层组在后）倒成从外到里。
func reversedChain(c C.Chain) []string {
	out := make([]string, 0, len(c))
	for i := len(c) - 1; i >= 0; i-- {
		out = append(out, c[i])
	}
	return out
}

// peerForHost 在 tailnet 对端里找服务器主机 host 所在的那台：host 是 IP 就按地址找；
// 配置的 hosts: 里有它就用那里的地址找；都不行时按 MagicDNS 机器名（host 的第一段）找。
func peerForHost(host string, hostIPs []netip.Addr, peers []tailnetPeer) (tailnetPeer, bool) {
	ips := map[string]bool{}
	if ip, err := netip.ParseAddr(host); err == nil {
		ips[ip.Unmap().String()] = true
	}
	for _, ip := range hostIPs {
		ips[ip.Unmap().String()] = true
	}
	for _, p := range peers {
		for _, ip := range p.IPs {
			if ips[ip] {
				return p, true
			}
		}
	}
	label, _, _ := strings.Cut(strings.ToLower(host), ".")
	for _, p := range peers {
		if label != "" && strings.ToLower(p.Name) == label {
			return p, true
		}
	}
	return tailnetPeer{}, false
}

// exitLeafChain 返回第一个可切换组一路选中到底的那个节点的链路（不含 petrel-via 中转）；没有组时为 nil。
func exitLeafChain(all map[string]C.Proxy) []string {
	names := groupNames(all)
	if len(names) == 0 {
		return nil
	}
	g, _ := selectorGroup(all[names[0]])
	dialerOf, selectedOf := dialerLookup(all), selectedLookup(all)
	leaf := resolveSelected(g.Now(), selectedOf)
	if leaf == "" {
		return nil
	}
	return chainOf(leaf, dialerOf, selectedOf)
}

// frontHops 从出口链路里挑出要单独测的前置：不是 ts、不是组、不是最后的出口本身。
// isGroup 对组返回 true。tsNext 是紧跟在 ts 后面的那一跳（前置所在的 tailnet 节点由它的地址找），没有 ts 时为空串。
func frontHops(chain []string, isGroup func(string) bool) (fronts []string, tsNext string) {
	for i, n := range chain {
		if n == tsProxyName && i+1 < len(chain) {
			tsNext = chain[i+1]
		}
		if i == len(chain)-1 || n == tsProxyName || isGroup(n) {
			continue
		}
		fronts = append(fronts, n)
	}
	return fronts, tsNext
}

// withMissing 在 fronts 后面接上 more 里还没有的名字（保持各自的顺序）：前置组的其余候选也测，弹层的读数靠它们。
func withMissing(fronts, more []string) []string {
	seen := make(map[string]bool, len(fronts))
	for _, n := range fronts {
		seen[n] = true
	}
	for _, n := range more {
		if n != "" && !seen[n] {
			seen[n] = true
			fronts = append(fronts, n)
		}
	}
	return fronts
}

// ---- 以下是 mihomo / tsnet 适配层 ----

// exitFrontCandidates 返回出口链路经过的前置组的全部候选名；出口不经前置组时为 nil。
func exitFrontCandidates(all map[string]C.Proxy, chain []string) []string {
	if len(chain) == 0 {
		return nil
	}
	l := newProxyLookups(all, nil)
	front := frontGroupOf(chain[len(chain)-1], l.dialerOf, l.isGroup, l.fronts)
	if front == "" {
		return nil
	}
	cands, _, _ := frontCandidates(all[front])
	names := make([]string, 0, len(cands))
	for _, c := range cands {
		names = append(names, c.Name())
	}
	return names
}

// CheckHealth 跑一轮链路体检，阻塞到测完（每项上限 5 秒，各项并发），然后 healthRev+1 并 publish。
// force 为 false 时跳过 25 秒内测过的（界面 30 秒一轮、回到前台都这样调）；切网、复查、刷新传 true。
// 一轮进行中再来强制请求时，那一轮测完紧接着再测一轮。仅 tailnet、tailnet 还没 Running 时什么也不做。
func CheckHealth(force bool) error {
	if !running() {
		return errors.New("not running")
	}
	mu.Lock()
	if !healthApplies(cur.Mode, cur.Tailnet) {
		mu.Unlock()
		return nil
	}
	if healthBusy {
		if force {
			healthPending = true
		}
		mu.Unlock()
		return nil
	}
	if !healthDue(force, healthLastAt, time.Now()) {
		mu.Unlock()
		return nil
	}
	healthBusy = true
	health.Checking = true
	cur.HealthRev++
	gen, mode := testGen, cur.Mode
	mu.Unlock()
	publish()

	for {
		res := runHealth(force, mode)
		mu.Lock()
		if gen != testGen || !active {
			mu.Unlock() // 期间停过或重启过：这一轮作废，状态已由 Start 复位
			return nil
		}
		res.Domestic.Hist = pushSample(healthHist, "domestic", sample{res.Domestic.OK, res.Domestic.MS})
		res.Overseas.Hist = pushSample(healthHist, "overseas", sample{res.Overseas.OK, res.Overseas.MS})
		res.Baseline.Hist = pushSample(healthHist, "baseline", sample{res.Baseline.OK, res.Baseline.MS})
		if res.Proxy != nil {
			res.Proxy.Hist = pushSample(healthHist, "proxy", sample{res.Proxy.OK, res.Proxy.MS})
		}
		if res.Tailnet != nil {
			res.Tailnet.Hist = pushSample(healthHist, "tailnet", sample{res.Tailnet.OK, res.Tailnet.MS})
		}
		again := healthPending
		healthPending = false
		healthLastAt = time.Now()
		res.At = healthLastAt.UnixMilli()
		res.Checking = again
		health = res
		healthBusy = again
		cur.HealthRev++
		mu.Unlock()
		publish()
		logf("debug", "health check: done")
		if !again {
			return nil
		}
		force = true
	}
}

// Health 返回最近一轮体检的 JSON（形状见 healthJSON）；没测过时各项为空。
func Health() string {
	mu.Lock()
	h := health
	mu.Unlock()
	if h.Fronts == nil {
		h.Fronts = []frontJSON{}
	}
	b, err := json.Marshal(h)
	if err != nil {
		return "{}"
	}
	return string(b)
}

// Traffic 返回 mihomo 此刻的上下行速率（字节/秒）JSON：{"up":N,"down":N}。没在运行时都是 0。
func Traffic() string {
	if !running() {
		return `{"up":0,"down":0}`
	}
	up, down := statistic.DefaultManager.Now()
	return fmt.Sprintf(`{"up":%d,"down":%d}`, up, down)
}

func runHealth(force bool, mode string) healthJSON {
	all := tunnel.Proxies()
	chain := exitLeafChain(all)
	fronts, tsNext := frontHops(chain, isGroupLookup(all))
	// 出口经前置组时，组里每条候选都测（docs/spec/front-picker.md）：结论只看链上那条，弹层与「固定的前置不通」要其余的读数
	fronts = withMissing(fronts, exitFrontCandidates(all, chain))

	var (
		wg             sync.WaitGroup
		dom, ovs, base checkJSON
		hop            *tailnetHopJSON
		frontRes       = make([]frontJSON, len(fronts))
		testURL        = defaultTestURL
		names          = groupNames(all)
		firstGroup     string
		proxy          *checkJSON
	)
	if len(names) > 0 {
		firstGroup = names[0]
		testURL = groupTestURL(all[firstGroup])
	}

	wg.Add(4)
	go func() { defer wg.Done(); dom = ruleCheck(domesticURL, domesticCode) }()
	go func() { defer wg.Done(); ovs = ruleCheck(overseasURL, overseasCode) }()
	go func() { defer wg.Done(); base = directCheck(all, domesticURL, domesticCode) }()
	go func() {
		defer wg.Done()
		var err error
		proxy, err = probeSelected(force, firstGroup)
		if err != nil {
			logf("warn", "health check: probe selected: %v", err)
		}
	}()
	for i, name := range fronts {
		p, ok := lookupProxy(name)
		if !ok {
			continue
		}
		wg.Add(1)
		go func(i int, p C.Proxy) {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), healthTimeout)
			defer cancel()
			// 独立探测可能被前置的目标白名单拒绝，不能把它写进自动组用于选路的健康记录。
			ms, err := adapter.NewProxy(p.Adapter()).URLTest(ctx, testURL, nil)
			frontRes[i] = frontJSON{Name: p.Name(), OK: err == nil && ms > 0, MS: int(ms)}
			if err != nil {
				frontRes[i].MS = 0
			}
		}(i, p)
	}
	if tsNext != "" && mode != ModeProxy {
		if p, ok := lookupProxy(tsNext); ok {
			wg.Add(1)
			go func() { defer wg.Done(); hop = tailnetHopCheck(all, p) }()
		}
	}
	wg.Wait()

	out := healthJSON{Domestic: &dom, Overseas: &ovs, Baseline: &base, Tailnet: hop, Fronts: []frontJSON{}}
	for i, f := range frontRes {
		if f.Name == "" {
			f.Name = fronts[i]
		}
		out.Fronts = append(out.Fronts, f)
	}
	// 组可能在测速期间自动回退或由人切换。仅把稳定的链作为本轮逐跳判断的依据。
	if !slices.Equal(chain, exitLeafChain(all)) {
		out.Tailnet, out.Fronts = nil, []frontJSON{}
		return out
	}
	if proxy != nil && len(chain) > 0 {
		proxy.Chain, _ = withVias(chain, currentVias())
		out.Proxy = proxy
		if proxy.OK {
			activeFronts, tsNext := frontHops(chain, isGroupLookup(all))
			confirmRouteHops(&out, activeFronts, tsNext)
		}
	}
	return out
}

// 出口确实传输了流量，即使前置不允许独立出网、或 UDP 服务端口不接 TCP。
// 保留单测的结果与耗时；整条线路提供可达性证据，不提供每一跳的延迟。
func confirmRouteHops(h *healthJSON, active []string, tsNext string) {
	for i, f := range h.Fronts {
		h.Fronts[i].ViaExit = !f.OK && slices.Contains(active, f.Name)
	}
	if h.Tailnet != nil {
		h.Tailnet.ViaExit = !h.Tailnet.OK && tsNext != ""
	}
}

func healthClient(dial func(ctx context.Context, network, addr string) (net.Conn, error)) *http.Client {
	// 根证书同 mihomo（系统证书加配置里加的）
	tlsConf := &tls.Config{RootCAs: ca.GetCertPool()}
	return &http.Client{
		Timeout: healthTimeout,
		// 「不跟随跳转」：要的就是第一跳的状态码（百度 200、Google 204）
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		Transport: &http.Transport{
			Proxy:             nil,
			DisableKeepAlives: true,
			DialContext:       dial,
			TLSClientConfig:   tlsConf,
		},
	}
}

// httpCheck 发一次 GET，计到收到响应头为止；状态码不是 want 算失败。
func httpCheck(client *http.Client, url string, want int) checkJSON {
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return checkJSON{Err: errDial}
	}
	t0 := time.Now()
	resp, err := client.Do(req)
	ms := int(time.Since(t0).Milliseconds())
	if err != nil {
		return checkJSON{Err: classifyErr(err)}
	}
	_ = resp.Body.Close()
	if resp.StatusCode != want {
		return checkJSON{Err: errStatus, Code: resp.StatusCode}
	}
	return checkJSON{OK: true, MS: max(ms, 1), Code: resp.StatusCode}
}

// ruleCheck 经 mihomo 的规则引擎发请求（inner 连接），并从连接表里读出它命中的规则与走的链。
func ruleCheck(url string, want int) checkJSON {
	host := hostOf(url)
	since := time.Now()
	stop := make(chan struct{})
	found := make(chan trackerHit, 1)
	go watchTracker(host, since, stop, found)
	client := healthClient(func(ctx context.Context, network, addr string) (net.Conn, error) {
		return inner.HandleTcp(tunnel.Tunnel, addr, "")
	})
	res := httpCheck(client, url, want)
	close(stop)
	select {
	case hit := <-found:
		res.Rule, res.Payload, res.Chain = hit.rule, hit.payload, hit.chain
	default:
	}
	return res
}

// trackerHit 是连接表里一条记录的规则与链（链已从外到里排好）。
type trackerHit struct {
	rule, payload string
	chain         []string
}

// watchTracker 在请求进行期间轮询连接表，找到这次 inner 连接就把记录送出（连接关了记录就没了，所以边测边找）。
func watchTracker(host string, since time.Time, stop <-chan struct{}, found chan<- trackerHit) {
	t := time.NewTicker(trackerPoll)
	defer t.Stop()
	for {
		var hit *trackerHit
		statistic.DefaultManager.Range(func(tr statistic.Tracker) bool {
			info := tr.Info()
			if info == nil || info.Metadata == nil || info.Metadata.Type != C.INNER || info.Metadata.Host != host || info.Start.Before(since) {
				return true
			}
			hit = &trackerHit{rule: info.Rule, payload: info.RulePayload, chain: reversedChain(info.Chain)}
			return false
		})
		if hit != nil {
			found <- *hit
			return
		}
		select {
		case <-stop:
			return
		case <-t.C:
		}
	}
}

// directCheck 固定经 DIRECT 发请求：直连基线，用来分辨「手机网络坏了」和「分流坏了」。
func directCheck(all map[string]C.Proxy, url string, want int) checkJSON {
	direct, ok := all["DIRECT"]
	if !ok {
		return checkJSON{Err: errDial}
	}
	d := proxydialer.New(direct, false)
	return httpCheck(healthClient(d.DialContext), url, want)
}

// tailnetHopCheck 经 ts 向前置的服务器地址建一次 TCP 连接计时，并从 tsnet 读出到它所在节点的路径。
func tailnetHopCheck(all map[string]C.Proxy, front C.Proxy) *tailnetHopJSON {
	out := &tailnetHopJSON{}
	addr := front.Addr()
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = addr
	}
	out.Peer, _, _ = strings.Cut(host, ".")

	if ts, ok := all[tsProxyName]; ok && addr != "" {
		d := proxydialer.New(ts, false)
		ctx, cancel := context.WithTimeout(context.Background(), healthTimeout)
		t0 := time.Now()
		c, err := d.DialContext(ctx, "tcp", addr)
		ms := int(time.Since(t0).Milliseconds())
		cancel()
		if err == nil {
			_ = c.Close()
			out.OK, out.MS = true, max(ms, 1)
		} else {
			out.Err = classifyErr(err)
		}
	} else {
		out.Err = errDial
	}

	var hostIPs []netip.Addr
	if hv, ok := resolver.DefaultHosts.Search(host, false); ok && hv != nil && !hv.IsDomain {
		hostIPs = hv.IPs
	}
	if st, ok := tailnetPeers(); ok {
		if p, ok := peerForHost(host, hostIPs, st); ok {
			out.Peer, out.Path, out.Relay = p.Name, p.Path, p.Relay
		}
	}
	return out
}

// tailnetPeers 取一次 tsnet 的对端列表（锁外调 tsnet）。
func tailnetPeers() ([]tailnetPeer, bool) {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return nil, false
	}
	lc, err := s.LocalClient()
	if err != nil {
		return nil, false
	}
	ctx, cancel := context.WithTimeout(context.Background(), healthTimeout)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return nil, false
	}
	out, ok := buildTailnetStatus(st, s.Hostname)
	if !ok {
		return nil, false
	}
	return out.Peers, true
}

// hostOf 取 URL 的主机名（体检的几个固定地址，不带端口）。
func hostOf(url string) string {
	rest := url
	if i := strings.Index(rest, "://"); i >= 0 {
		rest = rest[i+3:]
	}
	host, _, _ := strings.Cut(rest, "/")
	return host
}
