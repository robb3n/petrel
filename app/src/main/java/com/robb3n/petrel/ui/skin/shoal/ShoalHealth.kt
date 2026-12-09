package com.robb3n.petrel.ui.skin.shoal

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.robb3n.petrel.ExitIpPlace
import com.robb3n.petrel.ui.bounceClick
import com.robb3n.petrel.ui.model.Banner
import com.robb3n.petrel.ui.model.BannerIcon
import com.robb3n.petrel.ui.model.BannerTarget
import com.robb3n.petrel.ui.model.CheckCell
import com.robb3n.petrel.ui.model.CheckTone
import com.robb3n.petrel.ui.model.EXIT_IP_FAILED
import com.robb3n.petrel.ui.model.EXIT_IP_LOADING
import com.robb3n.petrel.ui.model.ExitIpUi
import com.robb3n.petrel.ui.model.HEALTH_PAGE_FOOT
import com.robb3n.petrel.ui.model.HealthItemUi
import com.robb3n.petrel.ui.model.HealthPageUi
import com.robb3n.petrel.ui.model.HomeUi
import com.robb3n.petrel.ui.model.PetrelActions
import com.robb3n.petrel.ui.model.PipTone
import com.robb3n.petrel.ui.model.RailTone
import com.robb3n.petrel.ui.model.RouteStop
import com.robb3n.petrel.ui.model.StopKind
import com.robb3n.petrel.ui.model.TrafficUi
import com.robb3n.petrel.ui.model.breakAfterHyphens
import com.robb3n.petrel.ui.model.railTone
import com.robb3n.petrel.ui.pressHighlight
import com.robb3n.petrel.ui.spinning
import com.robb3n.petrel.ui.skin.CssLines
import com.robb3n.petrel.ui.skin.CssText
import com.robb3n.petrel.ui.skin.LocalTabActive
import com.robb3n.petrel.ui.skin.cssLineBox
import com.robb3n.petrel.ui.skin.tabular

/*
 * 链路体检的界面（docs/spec/health-check.md）。画稿 docs/mockups/keystone-parity.html 的「建议」一栏：
 * 状态卡的体检三格与说明行（`.stat.ok/.bad/.wait`、`.hcap`）、红灯横幅（`.ban`）、当前链路的每站状态点与连线（`.route`、`.stop`、`.rail`、`.flow`）、
 * 中继提示（`.hint`）、上下行（`.traffic`）和体检详情页（`.dcard`）。
 */

// ---------------- 状态卡 ----------------

/**
 * `.stat`（体检格）：值 Oswald 500 22/25（「不通」换 Rubik 600 17），下面一行图标 13 + 标签 10.5。
 * Ok 勾（`--okDot`），Bad 粉底叉，Wait「…」加转圈（`--em`）。点了进体检详情页。
 */
@Composable
internal fun CheckStat(cell: CheckCell, bg: Color, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    val c = Shoal.colors
    val bad = cell.tone == CheckTone.Bad
    val ink = if (bad) c.pinkInk else c.tx2
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (bad) c.pink else bg)
            .then(if (onClick != null) Modifier.pressHighlight(onClickLabel = "看链路体检", role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 7.dp),
    ) {
        val valueColor = when (cell.tone) {
            CheckTone.Ok, CheckTone.Warn -> c.s0
            CheckTone.Bad -> c.pinkInk
            CheckTone.Wait, CheckTone.Idle -> c.tx2
        }
        if (bad) {
            // `.stat .v.zh`：汉字「不通」
            CssText(cell.value, ui(17f, FontWeight.SemiBold, 25f), valueColor, softWrap = false)
        } else {
            val style = ui(22f, FontWeight.Medium, 25f).copy(fontFamily = Oswald, letterSpacing = 0.01.em).tabular()
            val text = buildAnnotatedString {
                withStyle(SpanStyle(color = valueColor)) { append(cell.value) }
                if (cell.unit.isNotEmpty()) {
                    withStyle(SpanStyle(color = c.tx2, fontFamily = Rubik, fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp)) {
                        append(" ")
                        append(cell.unit)
                    }
                }
            }
            val box = androidx.compose.ui.platform.LocalDensity.current.run { style.lineHeight.toDp() }
            Text(text, style = style, maxLines = 1, softWrap = false, modifier = Modifier.cssLineBox(box))
        }
        Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            when (cell.tone) {
                CheckTone.Ok, CheckTone.Warn -> Icon(Ms.checkCircleFill, null, tint = c.okDot, modifier = Modifier.size(13.dp))
                CheckTone.Bad -> Icon(Ms.cancel, null, tint = c.pinkInk, modifier = Modifier.size(13.dp))
                CheckTone.Wait -> Icon(Ms.progressActivity, null, tint = c.em, modifier = Modifier.size(13.dp))
                CheckTone.Idle -> Unit
            }
            CssText(cell.label, ui(10.5f), ink, softWrap = false)
        }
    }
}

/** `.hcap`：三格下面一行「链路体检 · 3 秒前 · 30 秒一轮」，右边「详情 ›」进体检详情页。 */
@Composable
internal fun HealthCaption(text: String, onDetails: () -> Unit) {
    val c = Shoal.colors
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        CssText(text, ui(11.5f, lineHeight = 16f), c.heroInk.copy(alpha = 0.82f), Modifier.weight(1f), softWrap = false)
        Row(
            Modifier.clip(PillShape).pressHighlight(onClickLabel = "看链路体检", role = Role.Button, onClick = onDetails).padding(start = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CssText("详情", ui(11.5f, FontWeight.Medium, 16f), c.heroInk, softWrap = false)
            Icon(Ms.chevronRight, null, tint = c.heroInk, modifier = Modifier.size(16.dp).offset(x = 4.dp))
        }
    }
}

// ---------------- 横幅 ----------------

/** `.ban`：红灯时状态卡下面的粉色横幅（图标 20、标题 600 14/20、说明 12/1.5、动作胶囊 `--pinkInk` 底）。 */
@Composable
internal fun HealthBanner(b: Banner, a: PetrelActions) {
    val c = Shoal.colors
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .isleSurface(c, shape, color = c.pink)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = 12.dp, end = 14.dp, top = 12.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val icon = when (b.icon) {
            BannerIcon.LinkOff -> Ms.linkOff
            BannerIcon.Error -> Ms.error
            BannerIcon.WifiOff -> Ms.wifiOff
        }
        Icon(icon, null, tint = c.pinkInk, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            CssText(b.title, ui(14f, FontWeight.SemiBold, 20f), c.pinkInk)
            CssLines(b.desc, ui(12f, lineHeight = 18f), c.pinkInk.copy(alpha = 0.9f), Modifier.padding(top = 2.dp))
            val go = when (b.target) {
                BannerTarget.Details -> a.openHealth
                BannerTarget.Nodes -> a.openNodes
                BannerTarget.Tailnet -> a.openTailnet
                BannerTarget.Front -> ({ b.front?.let(a.openFront) ?: a.openNodes() })
            }
            Box(
                Modifier
                    .padding(top = 10.dp)
                    .bounceClick(onClickLabel = b.action, role = Role.Button, onClick = go)
                    .height(29.dp)
                    .clip(PillShape)
                    .background(c.pinkInk)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                CssText(b.action, ui(12.5f, FontWeight.Medium, 16f), c.pink, softWrap = false)
            }
        }
    }
}

// ---------------- 当前链路 ----------------

/** 站点左边那颗点的圆心离一行左缘多远：行内边距 10 + 点的左外边距 4 + 半径 5.5。 */
private val DotX = 19.5.dp
private val FlowEasing = CubicBezierEasing(0.45f, 0f, 0.55f, 1f)

private fun ShoalColors.dot(t: CheckTone): Color = when (t) {
    CheckTone.Ok -> okDot
    CheckTone.Warn -> warnDot
    CheckTone.Bad -> redFg
    CheckTone.Wait, CheckTone.Idle -> knob
}

/**
 * `.route`：本机 → … → 外网，每站一颗状态点（绿通、黄偏慢、红不通、灰没测到），两点之间一段 2dp 的连线：
 * 有一头红就画红虚线，后一站没测到画 `--sf3`。整条都通时一颗光点在首尾两颗点之间来回跑，单程 [TrafficUi.flowMillis]。
 * 出口那一站是 `.stop.sel`（`--butter` 底），带延迟徽章；摆法 C 时下面多一行出口 IP。
 */
@Composable
internal fun RouteCard(ui: HomeUi, a: PetrelActions) {
    val c = Shoal.colors
    val stops = ui.route
    // 每站在卡里的上沿与高度（px）：连线与光点按它们画
    val rows = remember(stops.size) { mutableStateListOf<Pair<Float, Float>?>().apply { repeat(stops.size) { add(null) } } }
    val flowing = ui.flowing && LocalTabActive.current
    val flow = if (flowing) {
        rememberInfiniteTransition(label = "routeFlow").animateFloat(
            0f, 1f, infiniteRepeatable(tween(ui.traffic?.flowMillis ?: 3600, easing = FlowEasing), RepeatMode.Reverse), label = "flow",
        )
    } else null
    val tones = stops.map { it.tone }
    Column(
        Modifier
            .padding(top = 12.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(c.sf2)
            .padding(6.dp)
            .drawWithContent {
                drawContent()
                val x = DotX.toPx()
                val centers = rows.map { r -> r?.let { it.first + it.second / 2f } }
                for (i in 0 until centers.size - 1) {
                    val ya = centers[i] ?: continue
                    val yb = centers[i + 1] ?: continue
                    drawRail(railTone(tones[i], tones[i + 1]), c, x, ya + 8.dp.toPx(), yb - 8.dp.toPx())
                }
                val f = flow?.value
                val y0 = centers.firstOrNull()
                val y1 = centers.lastOrNull()
                if (f != null && y0 != null && y1 != null) {
                    val center = Offset(x, y0 + (y1 - y0) * f)
                    // `box-shadow:0 0 6px 2px rgba(79,154,91,.45)` 的近似
                    drawCircle(Brush.radialGradient(listOf(c.okDot.copy(alpha = 0.45f), Color.Transparent), center, 9.dp.toPx()), 9.dp.toPx(), center)
                    drawCircle(c.okDot, 3.5.dp.toPx(), center)
                }
            },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val ip = ui.exitIp.takeIf { ui.exitIpPlace == ExitIpPlace.Chain }
        stops.forEachIndexed { i, stop ->
            val chip = stop.chip
            StopRow(
                stop, delay = ui.exitView, ip = if (stop.kind == StopKind.Exit) ip else null,
                // 前置那一站有「自动 / 固定」时点开前置弹层，否则同出口、tailnet 一样去节点页
                onClick = when {
                    chip != null -> ({ a.openFront(chip.group) })
                    stop.kind == StopKind.Exit || stop.kind == StopKind.Front || stop.kind == StopKind.Tailnet -> a.openNodes
                    else -> null
                },
                clickLabel = if (chip != null) "换前置" else "切换出口",
                modifier = Modifier.onPlaced { rows[i] = it.positionInParent().y to it.size.height.toFloat() },
            )
        }
    }
}

private fun DrawScope.drawRail(tone: RailTone, c: ShoalColors, x: Float, top: Float, bottom: Float) {
    if (bottom <= top) return
    val w = 2.dp.toPx()
    val color = when (tone) {
        RailTone.Ok -> c.okRail
        RailTone.Warn -> c.warnDot
        RailTone.Bad -> c.redFg
        RailTone.Unknown -> c.sf3
    }
    if (tone == RailTone.Bad) {
        val dash = 4.dp.toPx()
        drawLine(color, Offset(x, top), Offset(x, bottom), w, StrokeCap.Butt, PathEffect.dashPathEffect(floatArrayOf(dash, dash)))
    } else {
        drawRoundRect(color, Offset(x - w / 2f, top), androidx.compose.ui.geometry.Size(w, bottom - top), androidx.compose.ui.geometry.CornerRadius(w / 2f))
    }
}

/** `.stop`：一站（内边距 8/10、圆角 14、间距 10；点 11 外加 3dp 底色描边，左右外边距 4；名字 13.5/500，副文字 11.5，红 / 黄时跟着着色）。 */
@Composable
private fun StopRow(
    stop: RouteStop,
    delay: com.robb3n.petrel.ui.model.DelayView,
    ip: ExitIpUi?,
    onClick: (() -> Unit)?,
    clickLabel: String,
    modifier: Modifier,
) {
    val c = Shoal.colors
    val sel = stop.kind == StopKind.Exit
    val bg = if (sel) c.butter else c.sf2
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (sel) c.butter else Color.Transparent)
            .then(if (onClick != null) Modifier.pressHighlight(onClickLabel = clickLabel, role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.padding(horizontal = 1.dp).size(17.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
            Box(Modifier.size(11.dp).clip(CircleShape).background(c.dot(stop.tone)))
        }
        Column(Modifier.weight(1f)) {
            val nameColor = if (sel) c.butterInk else c.tx
            if (sel) CssLines(stop.name.breakAfterHyphens(), ui(13.5f, FontWeight.Medium), nameColor, maxLines = 2)
            else CssText(stop.name, ui(13.5f, FontWeight.Medium), nameColor)
            val subColor = when (stop.subTone) {
                CheckTone.Bad -> c.redFg
                CheckTone.Warn -> c.s2
                else -> if (sel) c.butterInk.copy(alpha = 0.78f) else c.tx2
            }
            CssText(stop.sub, ui(11.5f), subColor, Modifier.padding(top = 1.dp))
            when (ip) {
                is ExitIpUi.Ready -> IpLine(ip.ip.cc, ip.ip.line, onButter = true)
                ExitIpUi.Loading -> IpLine("··", EXIT_IP_LOADING, onButter = true)
                is ExitIpUi.Unavailable -> IpLine("—", EXIT_IP_FAILED, onButter = true)
                null -> Unit
            }
        }
        if (sel) LatBadge(delay.text, delay.band, stale = delay.stale)
        // `.stop .fchip{margin-left:2px}`
        stop.chip?.let { FrontChipView(it, Modifier.padding(start = 2.dp)) }
    }
}

/** `.hint`：链路卡底下的说明（图标 15 + 11.5/1.5 `--tx2`）：到前置走中继时说明原因。 */
@Composable
internal fun RouteHint(text: String) {
    val c = Shoal.colors
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
        Icon(Ms.info, null, tint = c.s2, modifier = Modifier.padding(top = 1.dp).size(15.dp))
        CssLines(text, ui(11.5f, lineHeight = 17.25f), c.tx2, Modifier.weight(1f))
    }
}

/** `.traffic`：上行 / 下行两格（34 高、`--sf2`、圆角 14；箭头 16 `--ol`、标签 11.5 `--tx2`、值 500 13 等宽 + 单位 11）。 */
@Composable
internal fun TrafficRow(t: TrafficUi) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TrafficCell(Ms.arrowUpward, "上行", t.up, Modifier.weight(1f))
        TrafficCell(Ms.arrowDownward, "下行", t.down, Modifier.weight(1f))
    }
}

@Composable
private fun TrafficCell(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, v: Pair<String, String>, modifier: Modifier) {
    val c = Shoal.colors
    Row(
        modifier.height(34.dp).clip(RoundedCornerShape(14.dp)).background(c.sf2).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = c.ol, modifier = Modifier.size(16.dp))
        CssText(label, ui(11.5f, lineHeight = 15f), c.tx2, softWrap = false)
        val text = buildAnnotatedString {
            withStyle(SpanStyle(color = c.tx)) { append(v.first) }
            withStyle(SpanStyle(color = c.tx2, fontSize = 11.sp)) {
                append(" ")
                append(v.second)
            }
        }
        val style = ui(13f, FontWeight.Medium, 17f).tabular()
        Text(
            text, style = style.copy(textAlign = androidx.compose.ui.text.style.TextAlign.End), maxLines = 1, softWrap = false,
            modifier = Modifier.weight(1f).cssLineBox(17.dp),
        )
    }
}

// ---------------- 体检详情页 ----------------

/** 「链路体检」二级页：顶栏「复查」，下面每项一张卡（`.dcard`）。 */
@Composable
internal fun ShoalHealth(ui: HealthPageUi, a: PetrelActions) {
    if (!ui.applies) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            ShoalAppBar("链路体检", onBack = a.back)
            Box(Modifier.fillMaxSize().padding(bottom = 100.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CssText(ui.idleTitle, ui(16f, FontWeight.Medium), Shoal.colors.tx)
                    CssText(ui.idleSub, ui(13f), Shoal.colors.tx2)
                }
            }
        }
        return
    }
    ScreenFrame(
        appBar = {
            ShoalAppBar("链路体检", end = 14.dp, onBack = a.back, actions = {
                MiniBtn(
                    ui.recheckLabel, a.recheck,
                    size = MiniSize.OnWall, enabled = !ui.checking,
                    leadingIcon = { tint, modifier -> Icon(Ms.sync, null, tint = tint, modifier = modifier.spinning(ui.checking)) },
                )
            })
        },
        floatingNav = false,
    ) {
        ui.items.forEachIndexed { i, item ->
            if (i > 0) Gap(12.dp)
            HealthItemCard(item)
        }
        Foot(HEALTH_PAGE_FOOT, side = 6.dp, top = 12.dp)
    }
}

/** `.dcard`：标题 600 15 + 本轮结果 500 13.5；目标 11.5 `--tx2`；实际走的链 12.5；「成功 n/5 · 中位 X ms」+ 最近 5 次的小条。 */
@Composable
private fun HealthItemCard(item: HealthItemUi) {
    val c = Shoal.colors
    Isle(padding = 0.dp) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CssText(item.title, ui(15f, FontWeight.SemiBold, 19.5f), c.tx, Modifier.weight(1f))
                val resColor = when (item.tone) {
                    CheckTone.Bad -> c.redFg
                    CheckTone.Warn -> c.s2
                    CheckTone.Wait, CheckTone.Idle -> c.tx2
                    CheckTone.Ok -> c.tx
                }
                CssText(item.result, ui(13.5f, FontWeight.Medium, 17.55f).tabular(), resColor, softWrap = false)
            }
            CssLines(item.target, ui(11.5f, lineHeight = 17.25f), c.tx2, Modifier.padding(top = 3.dp))
            CssLines(item.route, ui(12.5f, lineHeight = 18.75f), if (item.routeBad) c.redFg else c.tx, Modifier.padding(top = 3.dp))
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CssText(item.stats, ui(11.5f, lineHeight = 17.25f).tabular(), c.tx2, Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    item.pips.forEach { p ->
                        val (color, alpha) = when (p) {
                            PipTone.Ok -> c.okRail to 1f
                            PipTone.Bad -> c.redFg to 0.7f
                            PipTone.None -> c.sf3 to 1f
                        }
                        Box(Modifier.width(6.dp).height(12.dp).clip(RoundedCornerShape(2.dp)).background(color.copy(alpha = color.alpha * alpha)))
                    }
                }
            }
        }
    }
}
