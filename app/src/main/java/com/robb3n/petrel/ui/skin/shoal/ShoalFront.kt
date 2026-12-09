package com.robb3n.petrel.ui.skin.shoal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.robb3n.petrel.ui.model.FrontChip
import com.robb3n.petrel.ui.model.FrontSheetUi
import com.robb3n.petrel.ui.model.PetrelActions
import com.robb3n.petrel.ui.skin.CssText
import kotlinx.coroutines.launch

/*
 * 前置：自动 / 固定（画稿 docs/mockups/front-picker.html，规格 docs/spec/front-picker.md）。
 */

/**
 * `.fchip`：前置一站、底座前置一行右边的「自动 ▾ / 固定 ▾」（26 高、胶囊、`--sf` 底 + `--shPill`、字 500 12、
 * `padding:0 5 0 10`、`expand_more` 17 `--tx2`、间距 1）；[FrontChip.fixed] 时 `--ol` 底、`--onol` 字、没有投影。
 * 只是标识：点的是它所在的整行（打开前置弹层）。
 */
@Composable
internal fun FrontChipView(chip: FrontChip, modifier: Modifier = Modifier) {
    val c = Shoal.colors
    val fg = if (chip.fixed) c.onol else c.tx
    val face = if (chip.fixed) Modifier.clip(PillShape).background(c.ol) else Modifier.pillSurface(c, PillShape)
    Row(
        modifier.height(26.dp).then(face).padding(start = 10.dp, end = 5.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        CssText(chip.label, ui(12f, FontWeight.Medium, 16.2f), fg, softWrap = false)
        Icon(Ms.expandMore, null, tint = if (chip.fixed) c.onol else c.tx2, modifier = Modifier.size(17.dp))
    }
}

/** `--scrim`：浅色 rgba(42,30,10,.42)，深色 rgba(0,0,0,.6)。 */
private fun ShoalColors.sheetScrim(): Color = if (isDark) Color(0x99000000) else Color(0x6B2A1E0A)

/**
 * 前置弹层（`.sheet`：`--sf` 底、上两角 28、`padding:6 12 22`；`.grab` 34×4 `--sf3`、上下 6 / 14）：
 * 卡头「前置」，下面一块 `.card` 列出「自动」与每条前置（单选行，右边本轮测速），底下一行说明。
 * 点一行就切（[PetrelActions.selectFront]），弹层滑下去再收起（[PetrelActions.closeFront]）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShoalFrontSheet(ui: FrontSheetUi, a: PetrelActions) {
    val c = Shoal.colors
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = a.closeFront,
        sheetState = state,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = c.sf,
        contentColor = c.tx,
        tonalElevation = 0.dp,
        scrimColor = c.sheetScrim(),
        dragHandle = {
            Box(Modifier.padding(top = 12.dp, bottom = 14.dp).size(width = 34.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(c.sf3))
        },
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 22.dp)) {
            PopHead("前置", Modifier.padding(horizontal = 4.dp), sub = ui.sub, tile = { Tile(Ms.swapHoriz, TileTone.Brown) })
            ShoalCard(Modifier.padding(top = 12.dp)) {
                ui.rows.forEach { r ->
                    val v = r.delay
                    ListRow(
                        r.title,
                        sub = r.sub ?: "".takeIf { r.inUse },
                        subTail = if (!r.inUse) null else if (r.sub == null) "在用" else " · 在用",
                        subTailColor = if (r.selected) c.butterInk else c.mintInk,
                        icon = if (r.selected) Ms.radioButtonChecked else Ms.radioButtonUnchecked,
                        titleColor = if (r.muted && !r.selected) c.tx2 else null,
                        selected = r.selected,
                        role = Role.RadioButton,
                        onClick = r.target?.let { target ->
                            {
                                a.selectFront(ui.group, target)
                                scope.launch { state.hide() }.invokeOnCompletion { a.closeFront() }
                            }
                        },
                        trailing = v?.let { { LatBadge(it.text, it.band, stale = it.stale) } },
                    )
                }
            }
            Foot(ui.foot, top = 12.dp)
        }
    }
}
