package com.robb3n.petrel.ui.model

import com.robb3n.petrel.CheckErr
import com.robb3n.petrel.ConnMode
import com.robb3n.petrel.CoreState
import com.robb3n.petrel.FrontResult
import com.robb3n.petrel.HealthCheck
import com.robb3n.petrel.HealthData
import com.robb3n.petrel.HealthRepository
import com.robb3n.petrel.HealthSample
import com.robb3n.petrel.NetKind
import com.robb3n.petrel.PeerPath
import com.robb3n.petrel.ProxyGroupUi
import com.robb3n.petrel.ProxyUi
import com.robb3n.petrel.TailnetHop
import com.robb3n.petrel.Traffic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun running(mode: ConnMode = ConnMode.Both, tailnet: String = "Running") =
    CoreState("running", tailnet, listOf("100.64.0.20"), "", "", mode = mode)

private const val EXIT = "us-lax"
private const val FRONT = "tc-front"

private fun groupsWith(exitDelay: Int = 408, jp: Int = 382, hk: Int = 1350) = listOf(
    ProxyGroupUi(
        "PROXY", EXIT, "https://www.gstatic.com/generate_204",
        listOf(
            ProxyUi(EXIT, "ss", listOf("ts", FRONT, EXIT), exitDelay),
            ProxyUi("jp-iij", "ss", listOf("ts", FRONT, "jp-iij"), jp),
            ProxyUi("hk-direct", "ss", listOf("hk-direct"), hk),
        ),
    ),
)

private fun ok(ms: Int, rule: String = "", payload: String = "", chain: List<String> = emptyList(), hist: List<HealthSample> = List(5) { HealthSample(true, ms) }) =
    HealthCheck(ok = true, ms = ms, rule = rule, payload = payload, chain = chain, hist = hist)

private fun bad(err: CheckErr = CheckErr.Timeout, code: Int = 0, chain: List<String> = emptyList()) =
    HealthCheck(ok = false, ms = 0, code = code, err = err, chain = chain, hist = listOf(HealthSample(true, 50), HealthSample(false, 0)))

private fun hop(path: PeerPath = PeerPath.Direct, check: HealthCheck = ok(38), relay: String = "") = TailnetHop(check, "tc-u-se", path, relay)

private fun healthy(
    domestic: HealthCheck = ok(46, "RuleSet", "petrel-cn", listOf("DIRECT")),
    overseas: HealthCheck = ok(612, "Match", "", listOf("PROXY", EXIT)),
    baseline: HealthCheck = ok(44),
    tailnet: TailnetHop? = hop(),
    fronts: List<FrontResult> = listOf(FrontResult(FRONT, true, 121)),
    checking: Boolean = false,
) = HealthData(
    checking = checking, at = 1_000_000L, domestic = domestic, proxy = ok(408), overseas = overseas,
    tailnet = tailnet, baseline = baseline, fronts = fronts,
)

class HealthVerdictTest {
    @Test fun restrictedFrontConfirmedByTheSelectedRoute() {
        val groups = groupsWith()
        val chain = groups.first().proxies.first().chain
        val h = healthy().copy(
            proxy = ok(312, chain = chain),
            fronts = listOf(FrontResult(FRONT, false, 0, viaExit = true), FrontResult("standby", false, 0)),
            tailnet = hop(check = bad()).copy(viaExit = true),
        )
        val v = healthVerdict(h, groups)
        assertNull(v.fault)
        val stops = routeStops(chainOf(groups), h, v, Delay(312), "main", "phone", NetKind.Wifi, true)
        val front = stops.single { it.kind == StopKind.Front }
        assertEquals(CheckTone.Ok, front.tone)
        assertTrue(front.sub.contains("随出口验证"))
        assertFalse(front.sub.contains("ms"))
        assertEquals("随出口验证", h.fronts.first().delayView(false).text)
        assertEquals("不通", h.fronts.last().delayView(false).text)
        assertTrue(routeFlowing(stops))
        val switched = groups.map { it.copy(now = "hk-direct") }
        assertEquals(HealthLevel.Unknown, healthVerdict(h, switched).level)
        assertNull(h.forRoute(switched).tailnet)
    }

    @Test fun failedFullRouteStillRaisesAnAlarmWithAFreshLookingGroupDelay() {
        val groups = groupsWith()
        val chain = groups.first().proxies.first().chain
        val h = healthy().copy(proxy = bad(chain = chain))
        val verdict = healthVerdict(h, groups)
        assertEquals(HealthLevel.Bad, verdict.level)
        assertTrue(verdict.fault is HealthFault.Exit)
    }

    @Test fun appliesOnlyWithProxyAndRunningTailnet() {
        assertTrue(healthApplies(running(ConnMode.Both)))
        assertTrue(healthApplies(running(ConnMode.Proxy, "Disabled")))
        assertFalse(healthApplies(running(ConnMode.Tailnet)))
        assertFalse(healthApplies(running(ConnMode.Both, "NeedsLogin")))
        assertFalse(healthApplies(CoreState.STOPPED))
    }

    @Test fun neverCheckedIsUnknown() {
        val v = healthVerdict(HealthData.EMPTY, groupsWith())
        assertEquals(HealthLevel.Unknown, v.level)
        assertEquals(EXIT, v.exitName)
        assertEquals(408, v.exitMs)
    }

    @Test fun allGoodIsOk() {
        val v = healthVerdict(healthy(), groupsWith())
        assertEquals(HealthLevel.Ok, v.level)
        assertNull(v.fault)
        assertNull(healthBanner(v))
        assertEquals("已连接" to StatusTone.Live, v.level.tag())
        assertEquals("tailnet 与代理就绪 · 真实出口正常", healthSummary(v, ConnMode.Both, false))
    }

    @Test fun slowExitOrRelayIsSlow() {
        val slow = healthVerdict(healthy(), groupsWith(exitDelay = 1680))
        assertEquals(HealthLevel.Slow, slow.level)
        assertEquals("偏慢" to StatusTone.Warn, slow.level.tag())
        assertEquals("真实出口正常 · 出口延迟偏高", healthSummary(slow, ConnMode.Both, false))

        val relay = healthVerdict(healthy(tailnet = hop(PeerPath.Relay, ok(186), "hkg")), groupsWith(exitDelay = 1680))
        assertTrue(relay.slowByRelay)
        assertEquals("真实出口正常 · 到前置走中继，偏慢", healthSummary(relay, ConnMode.Both, false))

        val slowOverseas = healthVerdict(healthy(overseas = ok(2300)), groupsWith())
        assertEquals(HealthLevel.Slow, slowOverseas.level)

        // 出口不慢、只是到前置走中继：也算偏慢
        val relayOnly = healthVerdict(healthy(tailnet = hop(PeerPath.Relay, ok(150), "hkg")), groupsWith())
        assertEquals(HealthLevel.Slow, relayOnly.level)
        assertEquals("真实出口正常 · 到前置走中继，偏慢", healthSummary(relayOnly, ConnMode.Both, false))
    }

    @Test fun overseasFailurePointsAtDnsOrRouting() {
        val v = healthVerdict(healthy(overseas = bad(CheckErr.Status, 403, chain = listOf("DIRECT"))), groupsWith())
        assertEquals(HealthLevel.Bad, v.level)
        assertEquals(HealthFault.Overseas(direct = true), v.fault)
        assertEquals("异常" to StatusTone.Bad, v.level.tag())
        assertEquals("海外访问未通过 · 线路探测正常", healthSummary(v, ConnMode.Both, false))
        val b = healthBanner(v)!!
        assertEquals("海外访问未通过", b.title)
        assertEquals(BannerTarget.Details, b.target)
        assertTrue(b.desc.contains("直连"))
    }

    @Test fun domesticFailureUsesTheBaseline() {
        val phoneSide = healthVerdict(healthy(domestic = bad(), baseline = bad()), groupsWith())
        assertEquals(HealthFault.Domestic(baselineOk = false), phoneSide.fault)
        assertTrue(healthBanner(phoneSide)!!.desc.contains("手机网络"))

        val routing = healthVerdict(healthy(domestic = bad()), groupsWith())
        assertEquals(HealthFault.Domestic(baselineOk = true), routing.fault)
        assertTrue(healthBanner(routing)!!.desc.contains("分流"))
    }

    @Test fun everythingDownIsTheNetwork() {
        val v = healthVerdict(healthy(domestic = bad(), overseas = bad(), baseline = bad()), groupsWith())
        assertEquals(HealthFault.Network, v.fault)
        assertEquals(BannerIcon.WifiOff, healthBanner(v)!!.icon)
    }

    @Test fun frontDownBeatsExitDown() {
        val v = healthVerdict(
            healthy(overseas = bad(), fronts = listOf(FrontResult(FRONT, false, 0))),
            groupsWith(exitDelay = 0, jp = 0, hk = 1350),
        )
        assertEquals(HealthFault.Front(FRONT, affected = 2, bypass = "hk-direct"), v.fault)
        val b = healthBanner(v)!!
        assertEquals("前置 $FRONT 不通", b.title)
        assertEquals("换出口", b.action)
        assertEquals(BannerTarget.Nodes, b.target)
        assertTrue(b.desc.contains("hk-direct 不经这条前置"))
    }

    @Test fun exitDownNamesTheFastestOther() {
        val v = healthVerdict(healthy(overseas = bad()), groupsWith(exitDelay = 0))
        assertEquals(HealthFault.Exit(EXIT, okOthers = 2, fastest = "jp-iij" to 382), v.fault)
        assertEquals("当前出口不通 · 另有 2 个出口是通的", healthSummary(v, ConnMode.Both, false))
        assertTrue(healthBanner(v)!!.desc.contains("jp-iij 最快（382 ms）"))
    }

    @Test fun tailnetHopTimeoutIsItsOwnFaultButRefusedIsNot() {
        val timeout = healthVerdict(healthy(tailnet = hop(check = bad(CheckErr.Timeout))), groupsWith(exitDelay = 0))
        assertEquals(HealthFault.TailnetHop("tc-u-se"), timeout.fault)
        assertEquals(BannerTarget.Tailnet, healthBanner(timeout)!!.target)

        // 连上又被拒：tailnet 是通的，问题在前置自己
        val refused = healthVerdict(
            healthy(tailnet = hop(check = bad(CheckErr.Dial)), fronts = listOf(FrontResult(FRONT, false, 0))),
            groupsWith(exitDelay = 0),
        )
        assertTrue(refused.fault is HealthFault.Front)
    }
}

class HealthCellsTest {
    @Test fun cellsShowLastRoundOrWaitOrIdle() {
        val cells = checkCells(healthy(overseas = bad()), exitMs = 408, applies = true)
        assertEquals(listOf("46", "408", "不通"), cells.map { it.value })
        assertEquals(listOf(CheckTone.Ok, CheckTone.Ok, CheckTone.Bad), cells.map { it.tone })
        assertEquals(listOf("ms", "ms", ""), cells.map { it.unit })

        val first = checkCells(HealthData.EMPTY, exitMs = -1, applies = true)
        assertEquals(listOf("…", "…", "…"), first.map { it.value })
        assertTrue(first.all { it.tone == CheckTone.Wait })

        val off = checkCells(healthy(), exitMs = 408, applies = false)
        assertEquals(listOf("—", "—", "—"), off.map { it.value })
    }

    @Test fun captionAndAge() {
        assertEquals("链路体检 · 第一轮还没回来", healthCaption(HealthData.EMPTY, 0))
        assertEquals("链路体检 · 3 秒前 · 30 秒一轮", healthCaption(healthy(), 1_003_400))
        assertEquals("链路体检 · 复查中…", healthCaption(healthy(checking = true), 1_003_400))
        assertEquals("5 分钟前", ageText(300_000))
        assertEquals("2 小时前", ageText(7_200_000))
        assertEquals("0 秒前", ageText(-50))
    }

    @Test fun relayHintOnlyWhenRelayed() {
        assertNull(relayHint(healthy()))
        assertEquals(
            "到前置所在的 tc-u-se 走 DERP 中继（hkg）。打洞成功后会自动转直连；一直是中继就去 tailnet 页看。",
            relayHint(healthy(tailnet = hop(PeerPath.Relay, ok(186), "hkg"))),
        )
        assertEquals("到前置所在的 tc-u-se 走中继。打洞成功后会自动转直连；一直是中继就去 tailnet 页看。", relayHint(healthy(tailnet = hop(PeerPath.PeerRelay, ok(90)))))
        assertNull(relayHint(healthy(tailnet = hop(PeerPath.Relay, bad(), "hkg"))))
    }

    @Test fun disconnectHintByMode() {
        assertEquals("再点一次断开 · tailnet 与代理都会断", disconnectHint(ConnMode.Both))
        assertEquals("再点一次断开 · 代理会断", disconnectHint(ConnMode.Proxy))
    }
}

class RouteStopsTest {
    private val chain = listOf(Hop("ts", HopRole.Tailnet), Hop(FRONT, HopRole.Front), Hop(EXIT, HopRole.Exit))

    private fun stops(h: HealthData, exitMs: Int = 408, net: NetKind? = NetKind.Wifi) =
        routeStops(chain, h, healthVerdict(h, groupsWith(exitDelay = exitMs), exitMs), Delay(exitMs), "PROXY", "pjd110", net, applies = true)

    @Test fun allGoodFlows() {
        val s = stops(healthy())
        assertEquals(listOf("本机", "ts", FRONT, EXIT, "外网"), s.map { it.name })
        assertEquals("pjd110 · Wi-Fi", s[0].sub)
        assertEquals("tailnet 第一跳 · 到 tc-u-se 直连 · 38 ms", s[1].sub)
        assertEquals("代理前置 · 121 ms", s[2].sub)
        assertEquals("出口 · PROXY 当前选中", s[3].sub)
        assertEquals("Google 204 · 612 ms", s[4].sub)
        assertTrue(s.all { it.tone == CheckTone.Ok })
        assertTrue(routeFlowing(s))
    }

    @Test fun relayedTsIsYellowButStillFlows() {
        val s = stops(healthy(tailnet = hop(PeerPath.Relay, ok(186), "hkg")), exitMs = 1680)
        assertEquals(CheckTone.Warn, s[1].tone)
        assertEquals("tailnet 第一跳 · 到 tc-u-se 走中继 hkg · 186 ms", s[1].sub)
        assertEquals(CheckTone.Warn, s[3].tone)
        assertTrue(routeFlowing(s))
    }

    @Test fun frontDownGreysOutTheExit() {
        val s = stops(healthy(overseas = bad(), fronts = listOf(FrontResult(FRONT, false, 0))), exitMs = 0)
        assertEquals(CheckTone.Bad, s[2].tone)
        assertEquals("代理前置 · 不通", s[2].sub)
        assertEquals(CheckTone.Idle, s[3].tone)
        assertEquals("出口 · 前置不通，测不到", s[3].sub)
        assertEquals("不通", s[4].sub)
        assertFalse(routeFlowing(s))
        assertEquals(RailTone.Bad, railTone(s[1].tone, s[2].tone))
        assertEquals(RailTone.Bad, railTone(s[2].tone, s[3].tone))
    }

    @Test fun overseasOnlyFailureMarksTheLastStop() {
        val s = stops(healthy(overseas = bad(CheckErr.Status, 403)))
        assertEquals(CheckTone.Ok, s[3].tone)
        assertEquals("海外访问未通过", s[4].sub)
        assertEquals(CheckTone.Bad, s[4].subTone)
    }

    @Test fun firstRoundWaits() {
        val s = stops(HealthData.EMPTY, exitMs = -1)
        assertEquals(CheckTone.Ok, s[0].tone)
        assertTrue(s.drop(1).all { it.tone == CheckTone.Wait })
        assertEquals(RailTone.Unknown, railTone(s[0].tone, s[1].tone))
        assertFalse(routeFlowing(s))
    }

    @Test fun railTones() {
        assertEquals(RailTone.Ok, railTone(CheckTone.Ok, CheckTone.Ok))
        assertEquals(RailTone.Warn, railTone(CheckTone.Warn, CheckTone.Ok))
        assertEquals(RailTone.Unknown, railTone(CheckTone.Ok, CheckTone.Idle))
        assertEquals(RailTone.Bad, railTone(CheckTone.Bad, CheckTone.Idle))
    }

    @Test fun flowSpeedAndTrafficText() {
        assertEquals(3600, flowMillis(10 * 1024))
        assertEquals(2200, flowMillis(1024 * 1024))
        assertEquals(1000, flowMillis(6L * 1024 * 1024))
        assertEquals("18" to "KB/s", speedText(18 * 1024))
        assertEquals("1.4" to "MB/s", speedText((1.4 * 1024 * 1024).toLong()))
        assertEquals("12" to "MB/s", speedText(12L * 1024 * 1024))
        assertEquals("0" to "KB/s", speedText(0))
        assertEquals(TrafficUi("3" to "KB/s", "18" to "KB/s", 3600), trafficUi(Traffic(3 * 1024, 18 * 1024)))
    }
}

class HealthPageTest {
    @Test fun idleReasons() {
        assertEquals("VPN 未连接", buildHealthPage(CoreState.STOPPED, HealthData.EMPTY, emptyList()).idleTitle)
        assertEquals("仅 tailnet 不做体检", buildHealthPage(running(ConnMode.Tailnet), HealthData.EMPTY, emptyList()).idleTitle)
        assertEquals("tailnet 还没登录", buildHealthPage(running(ConnMode.Both, "NeedsLogin"), HealthData.EMPTY, emptyList()).idleTitle)
    }

    @Test fun fiveCardsWithChainsAndStats() {
        val p = buildHealthPage(running(), healthy(), groupsWith())
        assertTrue(p.applies)
        assertEquals(listOf("国内访问", "代理线路", "海外访问", "tailnet 第一跳", "直连基线"), p.items.map { it.title })
        assertEquals("RULE-SET petrel-cn → DIRECT", p.items[0].route)
        assertEquals("ts → $FRONT → $EXIT", p.items[1].route)
        assertEquals("Google 204 · 只走当前这条线路", p.items[1].target)
        assertEquals("MATCH → PROXY → $EXIT", p.items[2].route)
        assertEquals("直连 · 点对点 WireGuard", p.items[3].route)
        assertEquals("成功 5/5 · 中位 46 ms", p.items[0].stats)
        assertEquals(List(5) { PipTone.Ok }, p.items[0].pips)
        assertEquals("复查", p.recheckLabel)
    }

    @Test fun proxyOnlyHasNoTailnetCard() {
        val g = listOf(ProxyGroupUi("PROXY", "hk", "", listOf(ProxyUi("hk", "ss", listOf("hk"), 300))))
        val p = buildHealthPage(running(ConnMode.Proxy, "Disabled"), healthy(tailnet = null, fronts = emptyList()), g)
        assertEquals(listOf("国内访问", "代理线路", "海外访问", "直连基线"), p.items.map { it.title })
    }

    @Test fun failuresAndDirectOverseas() {
        val p = buildHealthPage(running(), healthy(overseas = bad(CheckErr.Status, 403, chain = listOf("DIRECT"))), groupsWith())
        val o = p.items[2]
        assertEquals("返回 403", o.result)
        assertEquals(CheckTone.Bad, o.tone)
        assertTrue(o.routeBad)
        assertTrue(o.route.endsWith("（被分到了直连，没走代理）"))
        assertEquals("成功 1/2 · 中位 50 ms", o.stats)
        assertEquals(listOf(PipTone.None, PipTone.None, PipTone.None, PipTone.Ok, PipTone.Bad), o.pips)
    }

    @Test fun waitingWhileChecking() {
        val p = buildHealthPage(running(), HealthData(checking = true), groupsWith())
        assertEquals("体检中", p.recheckLabel)
        assertEquals("…", p.items[0].result)
        assertEquals("还没有样本", p.items[0].stats)
    }

    @Test fun helpers() {
        assertEquals("超时", errText(bad(CheckErr.Timeout)))
        assertEquals("连不上", errText(bad(CheckErr.Dial)))
        assertEquals("成功 4/5 · 中位 55 ms", histStats(listOf(50, 60, 0, 40, 70).map { HealthSample(it > 0, it) }))
        assertEquals("GEOIP", ruleKeyword("GeoIP"))
        assertEquals("DOMAIN-SUFFIX", ruleKeyword("DomainSuffix"))
        assertNull(ruleRoute(HealthCheck(ok = false, ms = 0)))
        assertEquals("cp.cloudflare.com", testTargetLabel("http://cp.cloudflare.com/generate_204"))
    }
}

class HealthTextTest {
    @Test fun tileFollowsVerdict() {
        val s = running()
        assertEquals("408 ms", tileSubtitle(s, healthVerdict(healthy(), groupsWith())))
        assertEquals("偏慢 · 1680 ms", tileSubtitle(s, healthVerdict(healthy(), groupsWith(exitDelay = 1680))))
        assertEquals("海外不通", tileSubtitle(s, healthVerdict(healthy(overseas = bad()), groupsWith())))
        assertEquals("待登录", tileSubtitle(running(ConnMode.Both, "NeedsLogin"), HealthVerdict.UNKNOWN))
        assertEquals("已连接", tileSubtitle(running(ConnMode.Tailnet), HealthVerdict.UNKNOWN))
        assertEquals("未连接", tileSubtitle(CoreState.STOPPED, HealthVerdict.UNKNOWN))
    }

    @Test fun notificationFollowsVerdict() {
        val s = running()
        assertEquals(NotifText("已连接 · 真实出口正常", "$EXIT · 408 ms"), healthNotif(s, healthVerdict(healthy(), groupsWith()), "x", "y"))
        assertEquals(
            NotifText("已连接 · 偏慢", "$EXIT · 1680 ms · 到前置走中继"),
            healthNotif(s, healthVerdict(healthy(tailnet = hop(PeerPath.Relay, ok(186))), groupsWith(exitDelay = 1680)), "x", "y"),
        )
        assertEquals("当前出口不通", healthNotif(s, healthVerdict(healthy(overseas = bad()), groupsWith(exitDelay = 0)), "x", "y").title)
        // 没结论、不适用时交回原来的写法
        assertEquals(NotifText("x", "y"), healthNotif(s, healthVerdict(HealthData.EMPTY, groupsWith()), "x", "y"))
        assertEquals(NotifText("x", null), healthNotif(running(ConnMode.Tailnet), HealthVerdict.UNKNOWN, "x", null))
    }
}

class HealthParseTest {
    @Test fun parsesGoJson() {
        val json = """{"checking":false,"at":1700000000000,
            "domestic":{"ok":true,"ms":46,"rule":"RuleSet","payload":"petrel-cn","chain":["DIRECT"],"hist":[{"ok":true,"ms":46}]},
            "overseas":{"ok":false,"ms":0,"code":403,"err":"status","rule":"Match","payload":"","hist":[{"ok":false,"ms":0}]},
            "tailnet":{"ok":true,"ms":38,"rule":"","payload":"","hist":[],"peer":"tc-u-se","path":"relay","relay":"hkg"},
            "fronts":[{"name":"f","ok":true,"ms":121}]}"""
        val h = HealthRepository.parse(json)
        assertEquals(1700000000000L, h.at)
        assertEquals(listOf("DIRECT"), h.domestic!!.chain)
        assertEquals(CheckErr.Status, h.overseas!!.err)
        assertEquals(403, h.overseas!!.code)
        assertEquals(PeerPath.Relay, h.tailnet!!.path)
        assertEquals("hkg", h.tailnet!!.relay)
        assertNull(h.proxy)
        assertEquals(listOf(FrontResult("f", true, 121)), h.fronts)
    }

    @Test fun neverCheckedIsEmpty() {
        assertEquals(HealthData.EMPTY, HealthRepository.parse("""{"checking":false,"at":0,"fronts":null}"""))
    }
}
