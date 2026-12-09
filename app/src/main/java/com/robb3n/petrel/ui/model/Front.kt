package com.robb3n.petrel.ui.model

import com.robb3n.petrel.FrontResult
import com.robb3n.petrel.FrontGroupUi
import com.robb3n.petrel.HealthData
import com.robb3n.petrel.ProxyGroupUi
import com.robb3n.petrel.exitLeaf

/*
 * 前置：自动 / 固定（docs/spec/front-picker.md）。出口经前置组（Go 侧 `Fronts()`）、组里不止一条时，
 * 连接页前置那一站、节点页链路底座的前置一行右边有「自动 ▾ / 固定 ▾」，点开前置弹层换前置。
 * 固定就是 select 选中某条：只走它，它不通也不换（同 keystone 顶栏、MihomoBar）。纯函数，JVM 单测见 app/src/test。
 */

/** 「自动 ▾ / 固定 ▾」：[group] 是前置组名，点开前置弹层；[fixed] 时橄榄底。 */
data class FrontChip(val group: String, val label: String, val fixed: Boolean)

/** 前置弹层的一行：第一行是「自动最快 / 自动回退」，下面每条前置一行。 */
data class FrontRow(
    val title: String,
    /** 点了切到哪个成员（SelectProxy 的名字）；不能点时为 null。 */
    val target: String?,
    /** 没有可写的（不经别的节点、不是 DIRECT）时为 null，这一行只有标题。 */
    val sub: String?,
    /** 副文字后面接「在用」：自动挑的、正在用的那条。 */
    val inUse: Boolean,
    /** 本轮测速；「自动」那一行没有。 */
    val delay: DelayView?,
    val selected: Boolean,
    /** 灰掉：仅代理模式下经 ts 的候选。 */
    val muted: Boolean = false,
)

data class FrontSheetUi(
    val group: String,
    val sub: String,
    val rows: List<FrontRow>,
    val foot: String,
)

internal const val FRONT_FOOT_PIN = "选一条就固定：只走它，它不通也不换，连接页会报「固定的前置不通」。切换会断开经过前置的现有连接、刷新 DNS。"
internal const val FRONT_FOOT_SELECT = "只走选中的那条，它不通也不换。切换会断开经过前置的现有连接、刷新 DNS。"

/** 当前出口经过的前置组；出口不经前置组时为 null。 */
fun exitFront(groups: List<ProxyGroupUi>, fronts: List<FrontGroupUi>): FrontGroupUi? {
    val name = exitLeaf(groups)?.front?.takeIf { it.isNotEmpty() } ?: return null
    return fronts.firstOrNull { it.name == name }
}

/** 只有一条候选时没有钮、没有弹层，和以前一样。 */
fun frontChip(f: FrontGroupUi?): FrontChip? {
    if (f == null || f.proxies.size < 2) return null
    val fixed = f.pinned != null
    return FrontChip(f.name, if (fixed) "固定" else "自动", fixed)
}

internal fun FrontGroupUi.autoWord(): String = if (fallback) "自动回退" else "自动最快"

private fun FrontGroupUi.autoHow(): String = if (fallback) "按顺序用第一条通的" else "每轮测速挑最快的"

/** 候选的读数：体检测过的（docs/spec/health-check.md 的前置逐跳）优先，没有时用自动组自己的测速。 */
internal fun routeConfirmed(stale: Boolean) = DelayView(
    "随出口验证", Band.Ok, DelayReadout("随出口验证", "", timeout = false, ReadoutTone.Normal), stale,
)

internal fun FrontResult.delayView(stale: Boolean): DelayView =
    if (viaExit) routeConfirmed(stale) else Delay(if (ok) ms else 0).view(stale)

/** 体检里这条前置通不通；没测到为 null。 */
private fun HealthData.frontOk(name: String): Boolean? = fronts.firstOrNull { it.name == name }?.reachable

/**
 * 前置弹层。[exitName] 是经这组前置出去的当前出口（不经它时为 null），[tailnetOn] 为 false（仅代理）时经 ts 的候选变灰、不能点。
 * 只读的前置组（裸的 url-test / fallback）照样列出，只是不能点。
 */
fun frontSheet(f: FrontGroupUi, h: HealthData, exitName: String?, tailnetOn: Boolean): FrontSheetUi {
    val pinned = f.pinned
    val allDown = f.proxies.isNotEmpty() && f.proxies.all { h.frontOk(it.name) == false }
    val rows = mutableListOf<FrontRow>()
    if (f.auto.isNotEmpty()) {
        val how = f.autoHow()
        rows += FrontRow(
            title = f.autoWord(),
            target = f.auto.takeIf { f.selectable },
            sub = when {
                pinned != null -> how
                allDown -> "$how · 现在都不通"
                f.use.isNotEmpty() -> "$how · 现在用 ${f.use}"
                else -> how
            },
            inUse = false,
            delay = null,
            selected = pinned == null,
        )
    }
    // 「第 N 条」只在前置组自己就是 fallback 时写：select 包 fallback 时，select 里的顺序不一定是 fallback 的顺序
    val numbered = f.type == "Fallback"
    f.proxies.forEachIndexed { i, p ->
        val blocked = !tailnetOn && p.viaTailnet
        rows += FrontRow(
            title = p.name,
            target = p.name.takeIf { f.selectable && !blocked },
            sub = listOfNotNull(
                if (numbered) "第 ${i + 1} 条" else null,
                proxySubtitle(p),
                if (blocked) "仅代理模式下不可用" else null,
            ).joinToString(" · ").ifEmpty { null },
            inUse = pinned == null && !allDown && p.name == f.use,
            delay = h.fronts.firstOrNull { it.name == p.name }?.delayView(h.checking) ?: Delay(p.delay).view(h.checking),
            selected = p.name == pinned,
            muted = blocked,
        )
    }
    val foot = when {
        !f.selectable -> "${f.name} 是自动组，用哪条由 mihomo 挑；要能固定，配置里把它包进一个 select 组。"
        f.auto.isNotEmpty() -> FRONT_FOOT_PIN
        else -> FRONT_FOOT_SELECT
    }
    val sub = listOfNotNull(exitName?.let { "$it 经它出去" }, "读数是各条前置自己的测速").joinToString(" · ")
    return FrontSheetUi(group = f.name, sub = sub, rows = rows, foot = foot)
}

/** PetrelApp 用：按组名找前置组拼弹层；找不到（配置换了、VPN 断了）时为 null，弹层收起。 */
fun buildFrontSheet(group: String, groups: List<ProxyGroupUi>, fronts: List<FrontGroupUi>, h: HealthData, tailnetOn: Boolean): FrontSheetUi? {
    val f = fronts.firstOrNull { it.name == group } ?: return null
    val exit = exitLeaf(groups)?.takeIf { it.front == group }?.name
    return frontSheet(f, h, exit, tailnetOn)
}

/**
 * 自动挑的前置里有别的候选不通时，链路卡底下说明换到了哪条（不算毛病，三格、标签照常）。
 * 固定的、只有一条、在用的那条也不通（那是体检结论的事）时不说；仅代理模式下经 ts 的候选本来就用不了，不算。
 */
fun frontHint(f: FrontGroupUi?, h: HealthData, tailnetOn: Boolean): String? {
    if (f == null || f.auto.isEmpty() || f.pinned != null || f.proxies.size < 2) return null
    if (h.frontOk(f.use) != true) return null
    val usable = f.proxies.filter { tailnetOn || !it.viaTailnet }.map { it.name }
    val dead = usable.filter { h.frontOk(it) == false }
    if (dead.isEmpty()) return null
    val names = dead.joinToString("、")
    if (!f.fallback) return "$names 不通，挑了还通的 ${f.use}。"
    val before = dead.any { usable.indexOf(it) < usable.indexOf(f.use) }
    return if (before) "$names 不通，按顺序用了下一条 ${f.use}；恢复后新连接切回。" else "$names 不通，不影响在用的 ${f.use}。"
}
