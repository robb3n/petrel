package com.robb3n.petrel.ui.model

import com.robb3n.petrel.CheckErr
import com.robb3n.petrel.ConnMode
import com.robb3n.petrel.CoreState
import com.robb3n.petrel.FrontGroupUi
import com.robb3n.petrel.HealthCheck
import com.robb3n.petrel.HealthData
import com.robb3n.petrel.HealthSample
import com.robb3n.petrel.NetKind
import com.robb3n.petrel.PeerPath
import com.robb3n.petrel.ProxyGroupUi
import com.robb3n.petrel.TAILNET_NEEDS_LOGIN
import com.robb3n.petrel.TAILNET_RUNNING
import com.robb3n.petrel.TS_NODE
import com.robb3n.petrel.TailnetHop
import com.robb3n.petrel.Traffic
import com.robb3n.petrel.exitLeaf
import java.util.Locale

/*
 * 链路体检（docs/spec/health-check.md）推导出来的界面模型：状态卡三格、标签与摘要、横幅、链路每站的状态、
 * 体检详情页，以及磁贴与常驻通知的文字。纯函数，JVM 单测见 app/src/test。
 */

/** 体检在这个模式、这个状态下有没有意义：开了代理、VPN 在跑，tailnet + 代理还要 tailnet Running。同 Go 侧的 healthApplies。 */
fun healthApplies(s: CoreState): Boolean = s.running && when (s.mode) {
    ConnMode.Proxy -> true
    ConnMode.Both -> s.tailnet == TAILNET_RUNNING
    else -> false
}

/** 出问题的地方，按优先级只取一个（横幅、摘要、磁贴与通知都按它写）。 */
sealed interface HealthFault {
    /** 国内、海外都不通，直连基线也不通。 */
    data object Network : HealthFault

    /** 到前置所在 tailnet 节点的那一跳超时。 */
    data class TailnetHop(val peer: String) : HealthFault

    /** 出口链路上的前置 [name] 测不通；经它的出口有 [affected] 个，[bypass] 是不经它、测得通里最快的那个。 */
    data class Front(val name: String, val affected: Int, val bypass: String?) : HealthFault

    /**
     * 前置组（[group]）里固定的那条 [name] 测不通：固定的不替人换（docs/spec/front-picker.md）。
     * [alt] 是组里测得通、最快的另一条（名字、毫秒），没有时为 null。
     */
    data class FrontPinned(val group: String, val name: String, val alt: Pair<String, Int>?) : HealthFault

    /** 前置组里的 [names] 全都不通。[tailnetOk]：tailnet 第一跳测得通（问题不在 tailnet）。 */
    data class FrontsAllDown(val names: List<String>, val tailnetOk: Boolean) : HealthFault

    /** 当前出口 [name] 测不通；另外 [okOthers] 个测得通，最快的是 [fastest]（名字、毫秒）。 */
    data class Exit(val name: String, val okOthers: Int, val fastest: Pair<String, Int>?) : HealthFault

    /** 海外访问没过，线路测得通。[direct]：这次请求被分到了 DIRECT。 */
    data class Overseas(val direct: Boolean) : HealthFault

    /** 国内访问没过。[baselineOk]：直连基线是通的（问题多半在分流或国内 DNS）。 */
    data class Domestic(val baselineOk: Boolean) : HealthFault
}

enum class HealthLevel { Unknown, Ok, Slow, Bad }

/** 体检的结论：[slowByRelay] 是「偏慢」的原因之一：到前置走中继。 */
data class HealthVerdict(val level: HealthLevel, val fault: HealthFault?, val slowByRelay: Boolean, val exitName: String?, val exitMs: Int) {
    companion object {
        val UNKNOWN = HealthVerdict(HealthLevel.Unknown, null, false, null, -1)
    }
}

/** 代理线路偏慢的门槛之外，海外访问（要多一次 TLS 握手）≥ 这个数也算偏慢。 */
internal const val OVERSEAS_SLOW_MS = 2000

private val HealthCheck.bad get() = !ok

private fun TailnetHop.relayed() = path == PeerPath.Relay || path == PeerPath.PeerRelay

/**
 * 体检结论。[exitMs] 是界面上的出口延迟（主组选中项，-1 没测过，0 不通）。没测完过一轮时 [HealthLevel.Unknown]。
 * [fronts] 是前置组（Go 侧 `Fronts()`）：出口经前置组时，体检把组里每条候选都测了，结论只看链上正在用的那条。
 */
fun healthVerdict(
    h: HealthData,
    groups: List<ProxyGroupUi>,
    exitMs: Int = currentExit(groups)?.delay ?: -1,
    fronts: List<FrontGroupUi> = emptyList(),
): HealthVerdict {
    val leaf = exitLeaf(groups)
    val exitName = leaf?.chain?.lastOrNull() ?: leaf?.name
    if (h.forRoute(groups).at == 0L) return HealthVerdict.UNKNOWN.copy(exitName = exitName, exitMs = exitMs)
    val first = groups.firstOrNull()
    val dom = h.domestic
    val ovs = h.overseas
    val base = h.baseline
    val hop = h.tailnet
    val proxyBad = if (h.proxy?.chain?.isNotEmpty() == true) h.proxy.bad else h.proxy?.bad == true || exitMs == 0
    // 链上的前置：出口链路去掉 ts、中转与出口自己
    val onChain = leaf?.chain?.dropLast(1)?.filter { it != TS_NODE && it !in leaf.relays }.orEmpty()
    val badFront = h.fronts.firstOrNull { !it.reachable && it.name in onChain }
    val fault: HealthFault? = when {
        dom?.bad == true && base?.bad == true && ovs?.bad == true -> HealthFault.Network
        // 只有超时才算 tailnet 这一跳断了；连上又被拒（RST）说明 tailnet 是通的，是前置自己没在服务
        hop != null && !hop.viaExit && hop.check.bad && hop.check.err == CheckErr.Timeout -> HealthFault.TailnetHop(hop.peer)
        badFront != null -> frontFault(badFront.name, h, first, exitFront(groups, fronts))
        proxyBad -> {
            val others = first?.proxies.orEmpty().filter { it.name != first?.now && it.delay > 0 }
            HealthFault.Exit(exitName ?: first?.now.orEmpty(), others.size, others.minByOrNull { it.delay }?.let { it.name to it.delay })
        }
        ovs?.bad == true -> HealthFault.Overseas(direct = ovs.chain.lastOrNull() == "DIRECT")
        dom?.bad == true -> HealthFault.Domestic(baselineOk = base?.ok == true)
        else -> null
    }
    val relay = hop != null && (hop.check.ok || hop.viaExit) && hop.relayed()
    // 到前置走中继本身就算偏慢（手机上最常见的慢因，keystone 同样标黄）
    val slow = fault == null && (relay || (exitMs > 0 && Delay(exitMs).band != Band.Ok) || (ovs?.ok == true && ovs.ms >= OVERSEAS_SLOW_MS))
    val level = when {
        fault != null -> HealthLevel.Bad
        slow -> HealthLevel.Slow
        else -> HealthLevel.Ok
    }
    return HealthVerdict(level, fault, relay, exitName, exitMs)
}

/** 链上的前置 [name] 不通：在前置组里且组里不止一条时，分「都不通」「固定的不通」；自动挑的那条刚断（还没换）照旧是「前置不通」。 */
private fun frontFault(name: String, h: HealthData, first: ProxyGroupUi?, fg: FrontGroupUi?): HealthFault {
    val group = fg?.takeIf { it.proxies.size >= 2 && it.use == name }
    if (group != null) {
        val results = group.proxies.map { p -> h.fronts.firstOrNull { it.name == p.name } }
        if (results.all { it != null && !it.reachable }) return HealthFault.FrontsAllDown(group.proxies.map { it.name }, h.tailnet?.check?.ok == true)
        if (group.pinned != null) {
            val alt = results.filterNotNull().filter { it.ok && it.name != name }.minByOrNull { it.ms }
            return HealthFault.FrontPinned(group.name, name, alt?.let { it.name to it.ms })
        }
    }
    val members = first?.proxies.orEmpty()
    val bypass = members.filter { it.name != first?.now && name !in it.chain && it.delay > 0 }.minByOrNull { it.delay }?.name
    return HealthFault.Front(name, members.count { name in it.chain }, bypass)
}

// ---------------- 状态卡 ----------------

/** 体检一项的着色：通 / 偏慢 / 不通 / 还没测到（「…」）/ 没在体检（「—」）。 */
enum class CheckTone { Ok, Warn, Bad, Wait, Idle }

enum class CheckKey { Domestic, Proxy, Overseas }

/** 状态卡里体检的一格：[value] 是数字、「不通」「…」或「—」，[unit] 只有数字才有。点了进体检详情页。 */
data class CheckCell(val key: CheckKey, val label: String, val value: String, val unit: String, val tone: CheckTone)

private fun cellOf(key: CheckKey, label: String, ok: Boolean?, ms: Int, waiting: Boolean): CheckCell = when {
    ok == true -> CheckCell(key, label, "$ms", "ms", CheckTone.Ok)
    ok == false -> CheckCell(key, label, "不通", "", CheckTone.Bad)
    waiting -> CheckCell(key, label, "…", "", CheckTone.Wait)
    else -> CheckCell(key, label, "—", "", CheckTone.Idle)
}

/**
 * 状态卡三格「国内访问 / 代理线路 / 海外访问」。[applies] 为 false（没连上、待登录）时都是「—」；
 * 测过的显示上一轮（复查中也留着，整轮测完一起换），还没测到的「…」。代理线路用界面上的出口延迟（[exitMs]，同一份测速）。
 */
fun checkCells(h: HealthData, exitMs: Int, applies: Boolean): List<CheckCell> {
    val waiting = applies
    return listOf(
        cellOf(CheckKey.Domestic, "国内访问", h.domestic?.ok?.takeIf { applies }, h.domestic?.ms ?: 0, waiting),
        cellOf(CheckKey.Proxy, "代理线路", if (!applies || exitMs < 0) null else exitMs > 0, exitMs, waiting),
        cellOf(CheckKey.Overseas, "海外访问", h.overseas?.ok?.takeIf { applies }, h.overseas?.ms ?: 0, waiting),
    )
}

/** 「3 秒前」「5 分钟前」「2 小时前」。 */
fun ageText(millis: Long): String {
    val s = (millis / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> "$s 秒前"
        s < 3600 -> "${s / 60} 分钟前"
        else -> "${s / 3600} 小时前"
    }
}

/** 状态卡三格下面那一行：「链路体检 · 3 秒前 · 30 秒一轮」。 */
fun healthCaption(h: HealthData, now: Long): String = when {
    h.at == 0L -> "链路体检 · 第一轮还没回来"
    h.checking -> "链路体检 · 复查中…"
    else -> "链路体检 · ${ageText(now - h.at)} · 30 秒一轮"
}

/** 顶栏标签：已连接 / 偏慢 / 异常。 */
fun HealthLevel.tag(): Pair<String, StatusTone> = when (this) {
    HealthLevel.Unknown, HealthLevel.Ok -> "已连接" to StatusTone.Live
    HealthLevel.Slow -> "偏慢" to StatusTone.Warn
    HealthLevel.Bad -> "异常" to StatusTone.Bad
}

/** 已连接时状态卡的副文字：体检摘要。[checking] 且还没有结论时接「体检中…」。 */
fun healthSummary(v: HealthVerdict, mode: ConnMode, checking: Boolean): String {
    val ready = if (mode == ConnMode.Proxy) "仅代理" else "tailnet 与代理就绪"
    return when (v.level) {
        HealthLevel.Unknown -> if (checking) "$ready · 体检中…" else ConnStatus.Connected.sub(OFF_HINT, mode)
        HealthLevel.Ok -> "$ready · 真实出口正常"
        HealthLevel.Slow -> if (v.slowByRelay) "真实出口正常 · 到前置走中继，偏慢" else "真实出口正常 · 出口延迟偏高"
        HealthLevel.Bad -> when (val f = v.fault!!) {
            HealthFault.Network -> "网络不通 · 直连基线也不通"
            is HealthFault.TailnetHop -> "tailnet 第一跳不通 · 到 ${f.peer} 连不上"
            is HealthFault.Front -> "前置不通 · 经它的出口都用不了"
            is HealthFault.FrontPinned -> "固定的前置不通 · ${f.name}"
            is HealthFault.FrontsAllDown -> "前置都不通 · 经它们的出口都用不了"
            is HealthFault.Exit -> if (f.okOthers > 0) "当前出口不通 · 另有 ${f.okOthers} 个出口是通的" else "当前出口不通 · 其它出口也测不通"
            is HealthFault.Overseas -> "海外访问未通过 · 线路探测正常"
            is HealthFault.Domestic -> "国内访问未通过 · 百度没返回 200"
        }
    }
}

// ---------------- 横幅 ----------------

enum class BannerIcon { LinkOff, Error, WifiOff }

/** 横幅的动作：进体检详情、进节点页换出口、进 tailnet 页、打开前置弹层（[Banner.front] 是前置组名）。 */
enum class BannerTarget { Details, Nodes, Tailnet, Front }

data class Banner(val icon: BannerIcon, val title: String, val desc: String, val action: String, val target: BannerTarget, val front: String? = null)

/** 只有红灯（[HealthLevel.Bad]）才有横幅。 */
fun healthBanner(v: HealthVerdict): Banner? {
    val f = v.fault ?: return null
    return when (f) {
        HealthFault.Network -> Banner(
            BannerIcon.WifiOff, "网络不通", "国内、海外都不通，直连基线也不通：手机现在没有可用的网络。", "看详情", BannerTarget.Details,
        )
        is HealthFault.TailnetHop -> Banner(
            BannerIcon.LinkOff, "tailnet 第一跳不通",
            "到前置所在的 ${f.peer} 连不上，经 tailnet 的出口都用不了。去 tailnet 页看看它在不在线。", "看 tailnet", BannerTarget.Tailnet,
        )
        is HealthFault.Front -> Banner(
            BannerIcon.Error, "前置 ${f.name} 不通",
            buildString {
                append("到前置这一跳不通，经它的 ${f.affected} 个出口都用不了")
                if (f.bypass != null) append("；${f.bypass} 不经这条前置，是通的")
                append("。")
            },
            "换出口", BannerTarget.Nodes,
        )
        is HealthFault.FrontPinned -> Banner(
            BannerIcon.Error, "固定的前置不通",
            "${f.name} 不通，固定的不替你换" + (f.alt?.let { "；${it.first} 是通的（${it.second} ms）" } ?: "") + "。",
            "换前置", BannerTarget.Front, front = f.group,
        )
        is HealthFault.FrontsAllDown -> Banner(
            BannerIcon.Error, "前置都不通",
            "${f.names.joinToString("、")} 都连不上" + (if (f.tailnetOk) "，tailnet 是通的" else "") + "。经前置的出口都用不了。",
            "看详情", BannerTarget.Details,
        )
        is HealthFault.Exit -> Banner(
            BannerIcon.Error, "当前出口不通",
            if (f.fastest != null) "${f.name} 测不通；另外 ${f.okOthers} 个出口是通的，${f.fastest.first} 最快（${f.fastest.second} ms）。"
            else "${f.name} 测不通，其它出口也都测不通。",
            "换出口", BannerTarget.Nodes,
        )
        is HealthFault.Overseas -> Banner(
            BannerIcon.LinkOff, "海外访问未通过",
            if (f.direct) "Google 被分到了直连，没走代理：多半是 DNS 把它解析成了国内地址，或分流规则写错了。"
            else "Google 没返回 204，可当前线路测得通：多半是 DNS 或分流把它引到了别处。",
            "看详情", BannerTarget.Details,
        )
        is HealthFault.Domestic -> Banner(
            BannerIcon.LinkOff, "国内访问未通过",
            if (f.baselineOk) "百度没返回 200，可直连基线是通的：多半是分流或国内 DNS 的问题。"
            else "百度没返回 200，直连基线也不通：问题在手机网络这一侧，代理那边正常。",
            "看详情", BannerTarget.Details,
        )
    }
}

/** 链路卡底下的黄字提示：到前置走中继时说明原因。 */
fun relayHint(h: HealthData): String? {
    val hop = h.tailnet ?: return null
    if ((!hop.check.ok && !hop.viaExit) || !hop.relayed()) return null
    val via = if (hop.path == PeerPath.Relay && hop.relay.isNotEmpty()) "走 DERP 中继（${hop.relay}）" else "走中继"
    return "到前置所在的 ${hop.peer} $via。打洞成功后会自动转直连；一直是中继就去 tailnet 页看。"
}

// ---------------- 链路每站 ----------------

enum class StopKind { Local, Tailnet, Front, Relay, Exit, Internet }

/**
 * 链路上一站：左边一颗状态点（[tone]），副文字 [sub] 在出问题时跟着着色（[subTone]）。
 * [chip] 是前置那一站右边的「自动 ▾ / 固定 ▾」（出口经前置组、组里不止一条时才有），点这一站打开前置弹层。
 */
data class RouteStop(
    val name: String,
    val sub: String,
    val kind: StopKind,
    val tone: CheckTone,
    val subTone: CheckTone = CheckTone.Idle,
    val chip: FrontChip? = null,
)

/** tailnet 第一跳的读数按 tailnet 设备的 100 / 200 分档（代理的 1000 / 2000 见 [Delay.band]）。 */
fun tsBand(ms: Int): Band = when {
    ms < 0 -> Band.Idle
    ms == 0 -> Band.Bad
    ms < 100 -> Band.Ok
    ms < 200 -> Band.Warn
    else -> Band.Bad
}

/** 到前置的路径的写法：「直连」「走中继 hkg」「经节点中继」。 */
internal fun hopPathText(hop: TailnetHop): String? = when (hop.path) {
    PeerPath.Direct -> "直连"
    PeerPath.Relay -> if (hop.relay.isEmpty()) "走中继" else "走中继 ${hop.relay}"
    PeerPath.PeerRelay -> "经节点中继"
    PeerPath.Idle -> "空闲"
    PeerPath.Offline -> "离线"
    null -> null
}

private fun bandTone(b: Band): CheckTone = when (b) {
    Band.Ok -> CheckTone.Ok
    Band.Warn, Band.Bad -> CheckTone.Warn // 测得通就不标红：红只给不通
    Band.Idle -> CheckTone.Idle
}

/**
 * 连接页「当前链路」：本机 → [chain] 的各跳 → 外网，每站按体检标色。前面某一跳不通时，后面的前置与出口写「测不到」（灰点）。
 * [machine] 是本机名（节点名去掉 `-petrel`），[net] 是底层网络。[front] 是出口经过的前置组（[exitFront]）：
 * 它正在用的那一站挂上「自动 ▾ / 固定 ▾」，「都不通」「固定的不通」按体检结论写。
 */
fun routeStops(
    chain: List<Hop>,
    h: HealthData,
    verdict: HealthVerdict,
    exitDelay: Delay,
    group: String,
    machine: String,
    net: NetKind?,
    applies: Boolean,
    front: FrontGroupUi? = null,
): List<RouteStop> {
    val waiting = applies && h.at == 0L
    val stops = mutableListOf<RouteStop>()
    stops += when {
        verdict.fault == HealthFault.Network -> RouteStop("本机", "$machine · 没有可用的网络", StopKind.Local, CheckTone.Bad, CheckTone.Bad)
        net != null -> RouteStop("本机", "$machine · ${net.label}", StopKind.Local, CheckTone.Ok)
        else -> RouteStop("本机", machine, StopKind.Local, CheckTone.Idle)
    }
    var broken: String? = null // 前面断掉的那一跳的说法
    chain.forEach { hop ->
        stops += when (hop.role) {
            HopRole.Tailnet -> tailnetStop(hop, h.tailnet, waiting).also { if (it.tone == CheckTone.Bad) broken = "tailnet 不通" }
            HopRole.Front -> {
                val r = h.fronts.firstOrNull { it.name == hop.name }
                val chip = if (front != null && hop.name == front.use) frontChip(front) else null
                val f = verdict.fault
                when {
                    broken != null -> RouteStop(hop.name, "代理前置 · $broken，测不到", StopKind.Front, CheckTone.Idle)
                    // 自动挑的都不通时 mihomo 留着哪条都不算「在用」，这一站只写「前置」
                    chip != null && f is HealthFault.FrontsAllDown -> RouteStop(
                        if (front?.pinned != null) hop.name else "前置", "代理前置 · ${f.names.size} 条都不通",
                        StopKind.Front, CheckTone.Bad, CheckTone.Bad,
                    ).also { broken = "前置不通" }
                    chip != null && f is HealthFault.FrontPinned ->
                        RouteStop(hop.name, "代理前置 · 固定的这条不通", StopKind.Front, CheckTone.Bad, CheckTone.Bad).also { broken = "前置不通" }
                    r == null -> RouteStop(hop.name, if (waiting) "代理前置 · …" else "代理前置", StopKind.Front, if (waiting) CheckTone.Wait else CheckTone.Idle)
                    r.viaExit -> RouteStop(hop.name, "代理前置 · 已随出口验证", StopKind.Front, CheckTone.Ok)
                    r.ok -> RouteStop(hop.name, "代理前置 · ${r.ms} ms", StopKind.Front, bandTone(Delay(r.ms).band))
                    else -> RouteStop(hop.name, "代理前置 · 不通", StopKind.Front, CheckTone.Bad, CheckTone.Bad).also { broken = "前置不通" }
                }.copy(chip = chip)
            }
            // 中转（petrel-via）不是 mihomo 节点、测不了：先占位，下面按它后面那一站的颜色补
            HopRole.Relay -> RouteStop(hop.name, "中转", StopKind.Relay, CheckTone.Idle)
            HopRole.Exit -> {
                val cap = hop.caption(group)
                when {
                    broken != null -> RouteStop(hop.name, "出口 · $broken，测不到", StopKind.Exit, CheckTone.Idle)
                    !exitDelay.measured -> RouteStop(hop.name, cap, StopKind.Exit, if (waiting) CheckTone.Wait else CheckTone.Idle)
                    exitDelay.ms == 0 -> RouteStop(hop.name, cap, StopKind.Exit, CheckTone.Bad)
                    else -> RouteStop(hop.name, cap, StopKind.Exit, bandTone(exitDelay.band))
                }
            }
        }
    }
    // 中转跟着后面那一站走
    for (i in stops.indices.reversed()) {
        if (stops[i].kind == StopKind.Relay) {
            val next = stops.getOrNull(i + 1)?.tone ?: CheckTone.Idle
            stops[i] = stops[i].copy(tone = if (next == CheckTone.Bad) CheckTone.Idle else next)
        }
    }
    val ovs = h.overseas
    val proxyOk = exitDelay.ms > 0
    stops += when {
        ovs == null -> RouteStop("外网", if (waiting) "…" else "Google 204", StopKind.Internet, if (waiting) CheckTone.Wait else CheckTone.Idle)
        ovs.ok -> RouteStop("外网", "Google 204 · ${ovs.ms} ms", StopKind.Internet, if (ovs.ms >= OVERSEAS_SLOW_MS) CheckTone.Warn else CheckTone.Ok)
        proxyOk && broken == null -> RouteStop("外网", "海外访问未通过", StopKind.Internet, CheckTone.Bad, CheckTone.Bad)
        else -> RouteStop("外网", "不通", StopKind.Internet, CheckTone.Bad, CheckTone.Bad)
    }
    return stops
}

private fun tailnetStop(hop: Hop, t: TailnetHop?, waiting: Boolean): RouteStop {
    if (hop.blocked) return RouteStop(hop.name, TS_CAPTION_DISABLED, StopKind.Tailnet, CheckTone.Bad, CheckTone.Bad)
    if (t == null) {
        return if (waiting) RouteStop(hop.name, "tailnet 第一跳 · …", StopKind.Tailnet, CheckTone.Wait)
        else RouteStop(hop.name, TS_CAPTION_DETAILED, StopKind.Tailnet, CheckTone.Idle)
    }
    val path = hopPathText(t)
    val to = if (path != null) "到 ${t.peer} $path" else "到 ${t.peer}"
    return when {
        t.viaExit -> RouteStop(hop.name, "tailnet 第一跳 · $to · 已随出口验证", StopKind.Tailnet, if (t.relayed()) CheckTone.Warn else CheckTone.Ok)
        t.check.ok -> {
            val tone = if (t.relayed() || t.check.ms >= 200) CheckTone.Warn else CheckTone.Ok
            RouteStop(hop.name, "tailnet 第一跳 · $to · ${t.check.ms} ms", StopKind.Tailnet, tone, if (tone == CheckTone.Warn) CheckTone.Warn else CheckTone.Idle)
        }
        // 被拒：tailnet 这一跳是通的，前置自己没在服务（前置那一站会标红）
        t.check.err != CheckErr.Timeout -> RouteStop(hop.name, "tailnet 第一跳 · $to", StopKind.Tailnet, CheckTone.Ok)
        else -> RouteStop(hop.name, "tailnet 第一跳 · 到 ${t.peer} 不通", StopKind.Tailnet, CheckTone.Bad, CheckTone.Bad)
    }
}

/** 两站之间那段连线的颜色：有一头不通就红虚线；后一站没测到就灰；有一头偏慢就黄；否则绿。 */
enum class RailTone { Ok, Warn, Bad, Unknown }

fun railTone(a: CheckTone, b: CheckTone): RailTone = when {
    a == CheckTone.Bad || b == CheckTone.Bad -> RailTone.Bad
    b == CheckTone.Idle || b == CheckTone.Wait -> RailTone.Unknown
    a == CheckTone.Warn || b == CheckTone.Warn -> RailTone.Warn
    else -> RailTone.Ok
}

/** 整条都通（绿或黄）时光点来回跑。 */
fun routeFlowing(stops: List<RouteStop>): Boolean =
    stops.isNotEmpty() && stops.all { it.tone == CheckTone.Ok || it.tone == CheckTone.Warn }

/** 光点单程的毫秒数，随下行速率变：< 50 KB/s 3.6 秒、< 4 MB/s 2.2 秒、更快 1 秒（keystone 的 Proxy.flowMs）。 */
fun flowMillis(down: Long): Int = when {
    down < 50L * 1024 -> 3600
    down < 4L * 1024 * 1024 -> 2200
    else -> 1000
}

/** 速率的读数：「12」「KB/s」、「1.4」「MB/s」。 */
fun speedText(bytesPerSec: Long): Pair<String, String> {
    val b = bytesPerSec.coerceAtLeast(0)
    return if (b < 1024L * 1024) {
        "${(b + 512) / 1024}" to "KB/s"
    } else {
        val mb = b / (1024.0 * 1024)
        (if (mb < 10) String.format(Locale.ROOT, "%.1f", mb) else "${mb.toLong()}") to "MB/s"
    }
}

/** 链路卡底下的上行 / 下行。 */
data class TrafficUi(val up: Pair<String, String>, val down: Pair<String, String>, val flowMillis: Int)

fun trafficUi(t: Traffic?): TrafficUi = TrafficUi(speedText(t?.up ?: 0), speedText(t?.down ?: 0), flowMillis(t?.down ?: 0))

// ---------------- 体检详情页 ----------------

enum class PipTone { Ok, Bad, None }

/**
 * 详情页的一项：[target] 测的是什么，[result] 本轮的数（「46 ms」「超时」「返回 403」「连不上」「…」），
 * [route] 这次实际走的链，[routeBad] 时它本身就是原因（海外访问被分到了直连）。[stats]「成功 5/5 · 中位 52 ms」，[pips] 最近 5 次。
 */
data class HealthItemUi(
    val title: String,
    val target: String,
    val result: String,
    val tone: CheckTone,
    val route: String,
    val routeBad: Boolean,
    val stats: String,
    val pips: List<PipTone>,
)

data class HealthPageUi(
    /** 体检有没有意义（见 [healthApplies]）；没有时 [idleTitle] / [idleSub] 说明为什么。 */
    val applies: Boolean,
    val checking: Boolean,
    val items: List<HealthItemUi>,
    val idleTitle: String = "",
    val idleSub: String = "",
) {
    /** 顶栏按钮：「体检中」/「复查」。 */
    val recheckLabel: String get() = if (checking) "体检中" else "复查"
}

internal const val HEALTH_PAGE_FOOT = "显示本轮耗时。每项保留最近 5 次，中位数只算成功的。App 在前台时 30 秒一轮，回到前台立刻测一轮；后台只在连上和切网后各测一轮。"

/** mihomo 的规则类型名（`RuleSet`）换成配置里的写法（`RULE-SET`）。 */
internal fun ruleKeyword(rule: String): String = when (rule) {
    "RuleSet" -> "RULE-SET"
    "GeoIP" -> "GEOIP"
    "GeoSite" -> "GEOSITE"
    "Match" -> "MATCH"
    "Domain" -> "DOMAIN"
    "DomainSuffix" -> "DOMAIN-SUFFIX"
    "DomainKeyword" -> "DOMAIN-KEYWORD"
    "DomainRegex" -> "DOMAIN-REGEX"
    "DomainWildcard" -> "DOMAIN-WILDCARD"
    "IPCIDR" -> "IP-CIDR"
    "IPSuffix" -> "IP-SUFFIX"
    "IPASN" -> "IP-ASN"
    "DstPort" -> "DST-PORT"
    "ProcessName" -> "PROCESS-NAME"
    else -> rule.uppercase(Locale.ROOT)
}

/** 「RULE-SET petrel-cn → DIRECT」；连接表里没找到时为 null。 */
internal fun ruleRoute(c: HealthCheck): String? {
    if (c.rule.isEmpty() && c.chain.isEmpty()) return null
    val rule = listOf(ruleKeyword(c.rule), c.payload).filter { it.isNotEmpty() }.joinToString(" ")
    return (listOf(rule).filter { it.isNotEmpty() } + c.chain).joinToString(" → ")
}

/** 失败的写法：「超时」「返回 403」「连不上」。 */
internal fun errText(c: HealthCheck): String = when (c.err) {
    CheckErr.Timeout -> "超时"
    CheckErr.Status -> "返回 ${c.code}"
    else -> "连不上"
}

/** 「成功 4/5 · 中位 52 ms」：中位数只算成功的；一次都没成功时只写成功数。 */
internal fun histStats(hist: List<HealthSample>): String {
    if (hist.isEmpty()) return "还没有样本"
    val ok = hist.filter { it.ok }.map { it.ms }.sorted()
    val head = "成功 ${ok.size}/${hist.size}"
    if (ok.isEmpty()) return head
    val med = if (ok.size % 2 == 1) ok[ok.size / 2] else (ok[ok.size / 2 - 1] + ok[ok.size / 2]) / 2
    return "$head · 中位 $med ms"
}

/** 最近 5 次的小条，旧的在左；不够 5 次的在左边补空。 */
internal fun pips(hist: List<HealthSample>): List<PipTone> {
    val last = hist.takeLast(5).map { if (it.ok) PipTone.Ok else PipTone.Bad }
    return List(5 - last.size) { PipTone.None } + last
}

/** 测速 URL 的说法：Google 的 204 写「Google 204」，其余写主机名。 */
internal fun testTargetLabel(url: String): String {
    val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
    return if (host.endsWith("gstatic.com") || host.endsWith("google.com")) "Google 204" else host.ifEmpty { "测速地址" }
}

private fun item(
    title: String,
    target: String,
    c: HealthCheck?,
    checking: Boolean,
    route: String,
    routeBad: Boolean = false,
    okTone: (HealthCheck) -> CheckTone = { CheckTone.Ok },
): HealthItemUi = HealthItemUi(
    title = title,
    target = target,
    result = when {
        c == null -> if (checking) "…" else "—"
        c.ok -> "${c.ms} ms"
        else -> errText(c)
    },
    tone = when {
        c == null -> if (checking) CheckTone.Wait else CheckTone.Idle
        c.ok -> okTone(c)
        else -> CheckTone.Bad
    },
    route = route,
    routeBad = routeBad,
    stats = c?.let { histStats(it.hist) } ?: "还没有样本",
    pips = pips(c?.hist.orEmpty()),
)

/** 体检详情页。 */
fun buildHealthPage(s: CoreState, h: HealthData, groups: List<ProxyGroupUi>): HealthPageUi {
    if (!healthApplies(s)) {
        val (title, sub) = when {
            !s.running -> "VPN 未连接" to "连上之后才能体检"
            s.mode == ConnMode.Tailnet -> "仅 tailnet 不做体检" to "这个模式下没有代理，其它流量直接走手机网络"
            s.tailnet == TAILNET_NEEDS_LOGIN -> "tailnet 还没登录" to "登录之后代理才能用，体检随后开始"
            else -> "tailnet 还没就绪" to "tailnet ${s.tailnet}，就绪之后开始体检"
        }
        return HealthPageUi(applies = false, checking = false, items = emptyList(), idleTitle = title, idleSub = sub)
    }
    val waiting = h.checking || h.at == 0L
    val leaf = exitLeaf(groups)
    val first = groups.firstOrNull()
    val exitDelay = currentExit(groups)?.delay ?: -1
    // 代理线路用界面上的出口延迟（同一份测速），样本用体检记的
    val proxy = h.proxy?.let { p ->
        when {
            exitDelay > 0 -> p.copy(ok = true, ms = exitDelay)
            exitDelay == 0 -> p.copy(ok = false, ms = 0, err = if (p.err == CheckErr.None) CheckErr.Timeout else p.err)
            else -> p
        }
    }
    val ovs = h.overseas
    val ovsDirect = ovs != null && !ovs.ok && ovs.chain.lastOrNull() == "DIRECT"
    val items = mutableListOf(
        item("国内访问", "www.baidu.com · 要 HTTP 200 · 不跟随跳转", h.domestic, waiting, h.domestic?.let(::ruleRoute) ?: "—"),
        item(
            "代理线路", "${testTargetLabel(first?.testURL.orEmpty())} · 只走当前这条线路", proxy, waiting,
            leaf?.chain?.joinToString(" → ") ?: "—",
            okTone = { bandTone(Delay(it.ms).band) },
        ),
        item(
            "海外访问", "www.google.com/generate_204 · 要 HTTP 204", ovs, waiting,
            (ovs?.let(::ruleRoute) ?: "—") + if (ovsDirect) "（被分到了直连，没走代理）" else "",
            routeBad = ovsDirect,
            okTone = { if (it.ms >= OVERSEAS_SLOW_MS) CheckTone.Warn else CheckTone.Ok },
        ),
    )
    val tsInChain = leaf?.chain?.contains(TS_NODE) == true
    if (s.mode != ConnMode.Proxy && (tsInChain || h.tailnet != null)) {
        val t = h.tailnet
        val route = when {
            t == null -> "—"
            t.path == PeerPath.Direct -> "直连 · 点对点 WireGuard"
            t.path == PeerPath.Relay -> if (t.relay.isEmpty()) "中继 · DERP" else "中继 · DERP ${t.relay}"
            t.path == PeerPath.PeerRelay -> "中继 · 经 tailnet 节点"
            t.path == PeerPath.Idle -> "空闲：还没建立路径"
            t.path == PeerPath.Offline -> "离线"
            else -> "在 tailnet 里没找到这台"
        }
        items += item(
            "tailnet 第一跳", "${t?.peer ?: "前置"} · TCP 独立探测", t?.check, waiting, route,
            okTone = { c -> if (t?.relayed() == true || c.ms >= 200) CheckTone.Warn else CheckTone.Ok },
        ).let { row -> if (t?.viaExit == true) row.copy(result = "已随出口验证", tone = if (t.relayed()) CheckTone.Warn else CheckTone.Ok, stats = "TCP 独测 · ${row.stats}") else row }
    }
    items += item("直连基线", "www.baidu.com · 固定 DIRECT · 要 HTTP 200", h.baseline, waiting, "强制直连")
    return HealthPageUi(applies = true, checking = h.checking, items = items)
}

// ---------------- 磁贴与常驻通知 ----------------

/** 磁贴副标题：连接中、待登录照旧；连上后写出口延迟，偏慢写「偏慢 · 1680 ms」，红灯写哪里不通。 */
fun tileSubtitle(s: CoreState, v: HealthVerdict): String = when {
    s.vpn == "starting" -> "连接中"
    s.running && s.mode != ConnMode.Proxy && s.tailnet == TAILNET_NEEDS_LOGIN -> "待登录"
    !s.running -> "未连接"
    !healthApplies(s) -> "已连接"
    v.level == HealthLevel.Bad -> when (v.fault!!) {
        HealthFault.Network -> "网络不通"
        is HealthFault.TailnetHop -> "tailnet 不通"
        is HealthFault.Front, is HealthFault.FrontPinned, is HealthFault.FrontsAllDown -> "前置不通"
        is HealthFault.Exit -> "出口不通"
        is HealthFault.Overseas -> "海外不通"
        is HealthFault.Domestic -> "国内不通"
    }
    v.level == HealthLevel.Slow && v.exitMs > 0 -> "偏慢 · ${v.exitMs} ms"
    v.exitMs > 0 -> "${v.exitMs} ms"
    else -> "已连接"
}

/** 常驻通知的标题与正文：体检有结论时按它写，否则交给 [fallbackTitle] / [fallbackBody]（连接中、待登录、仅 tailnet）。 */
data class NotifText(val title: String, val body: String?)

fun healthNotif(s: CoreState, v: HealthVerdict, fallbackTitle: String, fallbackBody: String?): NotifText {
    if (!healthApplies(s) || v.level == HealthLevel.Unknown) return NotifText(fallbackTitle, fallbackBody)
    val exit = v.exitName
    return when (v.level) {
        HealthLevel.Ok -> NotifText("已连接 · 真实出口正常", listOfNotNull(exit, v.exitMs.takeIf { it > 0 }?.let { "$it ms" }).joinToString(" · ").ifEmpty { null })
        HealthLevel.Slow -> NotifText(
            "已连接 · 偏慢",
            listOfNotNull(exit, v.exitMs.takeIf { it > 0 }?.let { "$it ms" }, if (v.slowByRelay) "到前置走中继" else null).joinToString(" · ").ifEmpty { null },
        )
        else -> when (val f = v.fault!!) {
            HealthFault.Network -> NotifText("网络不通", "国内、海外、直连基线都不通")
            is HealthFault.TailnetHop -> NotifText("tailnet 第一跳不通", "到 ${f.peer} 连不上 · 经 tailnet 的出口都用不了")
            is HealthFault.Front -> NotifText("前置不通", "${f.name} 不通 · 经它的出口都用不了")
            is HealthFault.FrontPinned -> NotifText("固定的前置不通", "${f.name} 不通 · " + (f.alt?.let { "${it.first} 是通的" } ?: "固定的不替你换"))
            is HealthFault.FrontsAllDown -> NotifText("前置都不通", "${f.names.size} 条前置都连不上" + if (f.tailnetOk) " · tailnet 正常" else "")
            is HealthFault.Exit -> NotifText("当前出口不通", if (f.okOthers > 0) "${f.name} 测不通 · 另有 ${f.okOthers} 个是通的" else "${f.name} 测不通 · 其它出口也测不通")
            is HealthFault.Overseas -> NotifText("海外访问未通过", "线路探测正常 · 多半是 DNS 或分流")
            is HealthFault.Domestic -> NotifText("国内访问未通过", if (f.baselineOk) "代理正常 · 多半是分流或国内 DNS" else "代理正常 · 直连基线也不通")
        }
    }
}
