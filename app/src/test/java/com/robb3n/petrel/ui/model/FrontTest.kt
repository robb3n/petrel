package com.robb3n.petrel.ui.model

import com.robb3n.petrel.ConnMode
import com.robb3n.petrel.CoreState
import com.robb3n.petrel.FrontGroupUi
import com.robb3n.petrel.FrontResult
import com.robb3n.petrel.HealthCheck
import com.robb3n.petrel.HealthData
import com.robb3n.petrel.HealthSample
import com.robb3n.petrel.NetKind
import com.robb3n.petrel.PeerPath
import com.robb3n.petrel.ProxyGroupUi
import com.robb3n.petrel.ProxyUi
import com.robb3n.petrel.TailnetHop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// 前置：自动 / 固定（docs/spec/front-picker.md）。配置同 mba 的写法：front（select）= [front-auto, F1, F2]，出口经 front。
private const val EXIT = "tokyo-iij-via-tcuse"
private const val F1 = "tc-u-se-ss-front"
private const val F2 = "alt-ss-front"

private fun running(mode: ConnMode = ConnMode.Both) = CoreState("running", "Running", listOf("100.64.0.20"), "", "", mode = mode)

private fun ok(ms: Int) = HealthCheck(ok = true, ms = ms, hist = List(5) { HealthSample(true, ms) })

/** [pinned] 为 null 时是「自动」，在用 [use]；固定时在用的就是固定的那条。 */
private fun front(pinned: String? = null, use: String = F1, autoType: String = "URLTest", proxies: List<String> = listOf(F1, F2)) = FrontGroupUi(
    name = "front", type = "Selector", auto = "front-auto", autoType = autoType, selectable = true,
    now = pinned ?: "front-auto", use = pinned ?: use, testURL = "https://www.gstatic.com/generate_204",
    proxies = proxies.map { ProxyUi(it, "Shadowsocks", listOf("ts", it), 200) },
)

private fun groupsVia(f: FrontGroupUi, exitDelay: Int = 408) = listOf(
    ProxyGroupUi("PROXY", EXIT, "https://www.gstatic.com/generate_204", listOf(ProxyUi(EXIT, "ss", listOf("ts", f.use, EXIT), exitDelay, front = f.name))),
)

private fun health(f1: Int, f2: Int, checking: Boolean = false) = HealthData(
    checking = checking, at = 1_000_000L, domestic = ok(46), proxy = ok(408), overseas = ok(612),
    tailnet = TailnetHop(ok(38), "tc-u-se", PeerPath.Direct, ""), baseline = ok(44),
    fronts = listOf(FrontResult(F1, f1 > 0, f1), FrontResult(F2, f2 > 0, f2)),
)

class FrontVerdictTest {
    @Test fun deadCandidateOffTheChainIsNotAFault() {
        // 体检把组里每条候选都测了：没在用的那条不通，不算毛病
        val f = front()
        val v = healthVerdict(health(121, 0), groupsVia(f), 408, listOf(f))
        assertEquals(HealthLevel.Ok, v.level)
        assertNull(v.fault)
        assertEquals("$F2 不通，挑了还通的 $F1。", frontHint(f, health(121, 0), tailnetOn = true))
    }

    @Test fun fallbackHintSaysItMovedDown() {
        val f = front(use = F2, autoType = "Fallback")
        assertEquals("$F1 不通，按顺序用了下一条 $F2；恢复后新连接切回。", frontHint(f, health(0, 344), tailnetOn = true))
        assertEquals("$F2 不通，不影响在用的 $F1。", frontHint(front(autoType = "Fallback"), health(121, 0), tailnetOn = true))
    }

    @Test fun noHintWhenPinnedOrAllGoodOrProxyOnly() {
        assertNull(frontHint(front(pinned = F1), health(121, 0), tailnetOn = true))
        assertNull(frontHint(front(), health(121, 344), tailnetOn = true))
        assertNull(frontHint(null, health(121, 0), tailnetOn = true))
        // 仅代理模式下经 ts 的候选本来就用不了
        assertNull(frontHint(front(), health(121, 0), tailnetOn = false))
    }

    @Test fun pinnedFrontDownIsItsOwnFault() {
        val f = front(pinned = F2)
        val h = health(121, 0)
        val v = healthVerdict(h, groupsVia(f, exitDelay = 0), 0, listOf(f))
        assertEquals(HealthFault.FrontPinned("front", F2, F1 to 121), v.fault)
        assertEquals("固定的前置不通 · $F2", healthSummary(v, ConnMode.Both, checking = false))
        val b = healthBanner(v)!!
        assertEquals("固定的前置不通", b.title)
        assertEquals("$F2 不通，固定的不替你换；$F1 是通的（121 ms）。", b.desc)
        assertEquals("换前置", b.action)
        assertEquals(BannerTarget.Front, b.target)
        assertEquals("front", b.front)
        assertEquals("前置不通", tileSubtitle(running(), v))
        assertEquals(NotifText("固定的前置不通", "$F2 不通 · $F1 是通的"), healthNotif(running(), v, "t", "b"))
    }

    @Test fun allFrontsDown() {
        val f = front()
        val v = healthVerdict(health(0, 0), groupsVia(f, exitDelay = 0), 0, listOf(f))
        assertEquals(HealthFault.FrontsAllDown(listOf(F1, F2), tailnetOk = true), v.fault)
        assertEquals("前置都不通 · 经它们的出口都用不了", healthSummary(v, ConnMode.Both, checking = false))
        val b = healthBanner(v)!!
        assertEquals("前置都不通", b.title)
        assertEquals("$F1、$F2 都连不上，tailnet 是通的。经前置的出口都用不了。", b.desc)
        assertEquals(BannerTarget.Details, b.target)
        assertEquals(NotifText("前置都不通", "2 条前置都连不上 · tailnet 正常"), healthNotif(running(), v, "t", "b"))
    }

    @Test fun autoFrontJustBrokeIsThePlainFrontFault() {
        // 自动挑的那条刚断、mihomo 还没换：照旧「前置不通」
        val f = front()
        val v = healthVerdict(health(0, 344), groupsVia(f, exitDelay = 0), 0, listOf(f))
        assertTrue(v.fault is HealthFault.Front)
    }

    @Test fun singleCandidateHasNoChipAndOldTexts() {
        val f = front(proxies = listOf(F1))
        assertNull(frontChip(f))
        val v = healthVerdict(health(0, 0).copy(fronts = listOf(FrontResult(F1, false, 0))), groupsVia(f, exitDelay = 0), 0, listOf(f))
        assertTrue(v.fault is HealthFault.Front)
    }
}

class FrontRouteTest {
    private fun stops(f: FrontGroupUi, h: HealthData, exitMs: Int = 408): List<RouteStop> {
        val g = groupsVia(f, exitMs)
        val chain = chainOf(g)
        return routeStops(chain, h, healthVerdict(h, g, exitMs, listOf(f)), Delay(exitMs), "PROXY", "pjd110", NetKind.Wifi, applies = true, front = f)
    }

    @Test fun frontStopCarriesTheChip() {
        val s = stops(front(), health(121, 344))
        assertEquals(listOf("本机", "ts", F1, EXIT, "外网"), s.map { it.name })
        assertEquals(FrontChip("front", "自动", fixed = false), s[2].chip)
        assertEquals("代理前置 · 121 ms", s[2].sub)
        assertNull(s[3].chip)
        assertEquals(FrontChip("front", "固定", fixed = true), stops(front(pinned = F2), health(121, 344))[2].chip)
    }

    @Test fun pinnedDeadStop() {
        val s = stops(front(pinned = F2), health(121, 0), exitMs = 0)
        assertEquals(F2, s[2].name)
        assertEquals("代理前置 · 固定的这条不通", s[2].sub)
        assertEquals(CheckTone.Bad, s[2].tone)
        assertEquals("出口 · 前置不通，测不到", s[3].sub)
    }

    @Test fun allDownStopIsJustFront() {
        val s = stops(front(), health(0, 0), exitMs = 0)
        assertEquals("前置", s[2].name)
        assertEquals("代理前置 · 2 条都不通", s[2].sub)
        // 固定时名字留着固定的那条
        assertEquals(F2, stops(front(pinned = F2), health(0, 0), exitMs = 0)[2].name)
    }

    @Test fun homeUsesFrontsForHintAndChip() {
        val f = front()
        val home = buildHome(
            running(), com.robb3n.petrel.ConfigInfo(present = true, name = "c.yaml", imported = true, timeMillis = 0), com.robb3n.petrel.ImportUi(),
            groupsVia(f), null, "pjd110-petrel", health = health(121, 0), fronts = listOf(f),
        )
        assertEquals(FrontChip("front", "自动", false), home.route[2].chip)
        assertEquals("$F2 不通，挑了还通的 $F1。", home.hint)
    }
}

class FrontSheetTest {
    @Test fun autoSheet() {
        val ui = frontSheet(front(), health(121, 344), EXIT, tailnetOn = true)
        assertEquals("front", ui.group)
        assertEquals("$EXIT 经它出去 · 读数是各条前置自己的测速", ui.sub)
        val (auto, r1, r2) = ui.rows
        assertEquals("自动最快", auto.title)
        assertEquals("每轮测速挑最快的 · 现在用 $F1", auto.sub)
        assertTrue(auto.selected)
        assertEquals("front-auto", auto.target)
        assertNull(auto.delay)
        assertEquals(F1, r1.title)
        assertEquals("经 ts", r1.sub)
        assertTrue(r1.inUse)
        assertFalse(r1.selected)
        assertEquals("121 ms", r1.delay?.text)
        assertEquals(F2, r2.target)
        assertFalse(r2.inUse)
        assertEquals(FRONT_FOOT_PIN, ui.foot)
    }

    @Test fun pinnedSheet() {
        val ui = frontSheet(front(pinned = F2, autoType = "Fallback"), health(121, 0), EXIT, tailnetOn = true)
        val (auto, r1, r2) = ui.rows
        assertEquals("自动回退", auto.title)
        assertEquals("按顺序用第一条通的", auto.sub)
        assertFalse(auto.selected)
        assertFalse(r1.inUse)
        assertTrue(r2.selected)
        assertEquals("不通", r2.delay?.text)
    }

    @Test fun allDownSaysSo() {
        assertEquals("每轮测速挑最快的 · 现在都不通", frontSheet(front(), health(0, 0), EXIT, tailnetOn = true).rows[0].sub)
    }

    @Test fun proxyOnlyGreysOutTailnetCandidates() {
        val r = frontSheet(front(), health(121, 344), EXIT, tailnetOn = false).rows[1]
        assertTrue(r.muted)
        assertNull(r.target)
        assertEquals("经 ts · 仅代理模式下不可用", r.sub)
    }

    @Test fun candidateWithNothingToSayHasNoSub() {
        // 不经别的节点、也不是 DIRECT 的候选：副文字为 null（不留一行空的）
        val f = front().let { it.copy(proxies = it.proxies.map { p -> p.copy(chain = listOf(p.name)) }) }
        val (_, r1, r2) = frontSheet(f, health(121, 344), EXIT, tailnetOn = true).rows
        assertNull(r1.sub)
        assertTrue(r1.inUse)
        assertNull(r2.sub)
    }

    @Test fun bareAutoGroupIsReadOnly() {
        val bare = FrontGroupUi(
            "bare", "Fallback", "bare", "Fallback", selectable = false, now = "", use = F1, testURL = "u",
            proxies = listOf(ProxyUi(F1, "ss", listOf("ts", F1), 121), ProxyUi(F2, "ss", listOf("ts", F2), 344)),
        )
        val ui = frontSheet(bare, HealthData.EMPTY, null, tailnetOn = true)
        assertTrue(ui.rows.all { it.target == null })
        assertEquals("第 1 条 · 经 ts", ui.rows[1].sub)
        assertTrue(ui.rows[1].inUse)
        // 体检没测到时用自动组自己的测速
        assertEquals("121 ms", ui.rows[1].delay?.text)
        assertEquals("读数是各条前置自己的测速", ui.sub)
        assertTrue(ui.foot.startsWith("bare 是自动组"))
        assertEquals(FrontChip("bare", "自动", false), frontChip(bare))
    }

    @Test fun plainSelectFrontIsAlwaysPinned() {
        val plain = front(pinned = F1).copy(auto = "", autoType = "")
        val ui = frontSheet(plain, health(121, 344), EXIT, tailnetOn = true)
        assertEquals(listOf(F1, F2), ui.rows.map { it.title })
        assertEquals(FRONT_FOOT_SELECT, ui.foot)
        assertEquals(FrontChip("front", "固定", true), frontChip(plain))
    }

    @Test fun buildFrontSheetFollowsTheExit() {
        val f = front()
        assertEquals("$EXIT 经它出去 · 读数是各条前置自己的测速", buildFrontSheet("front", groupsVia(f), listOf(f), HealthData.EMPTY, true)?.sub)
        assertNull(buildFrontSheet("gone", groupsVia(f), listOf(f), HealthData.EMPTY, true))
    }
}

class FrontNodesTest {
    @Test fun baseFrontRowOpensThePicker() {
        val f = front()
        val ui = buildNodes(running(), groupsVia(f), testing = false, health = health(121, 344), fronts = listOf(f))
        val base = ui.baseNodes.single { it.name == F1 }
        assertEquals("代理前置 · 2 条可选", base.caption)
        assertEquals(FrontChip("front", "自动", false), base.chip)
        assertEquals("121 ms", base.badge?.text)
        assertEquals("前置点开可换", ui.baseNote)
        assertEquals("经 ts → $F1 · 当前出站", ui.groups[0].members[0].subtitle)
        // 没有前置组时照旧
        val old = buildNodes(running(), groupsVia(f), testing = false, health = health(121, 344))
        assertNull(old.baseNodes.single { it.name == F1 }.chip)
        assertEquals("不参与切换", old.baseNote)
    }
}
