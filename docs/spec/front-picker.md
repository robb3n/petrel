# 前置：自动 / 固定

2026-12-09 照 keystone 顶栏、MihomoBar 的前置菜单加的。画稿是 `docs/mockups/front-picker.html`（「建议」两栏，状态用查询串 `scen` / `pin` / `kind` / `theme` 切；`fix` 那一档是当时的分叉，人定了「不通也不换」）。

## 语义

「固定」就是前置组（select）选中某一条：**只走它，它不通也不换**，连接页报「固定的前置不通」。和 keystone、MihomoBar 同一个意思。

- 不用 mihomo 自带的 url-test / fallback 钉住（`/proxies/<自动组>` 的 PUT）：那种「固定」在 url-test 上是临时绕开，在 fallback 上断一次就自己解除，三个客户端会是三个意思。
- 固定的选择由 `SelectProxy` 写进 cachefile，重启后 mihomo 的 `patchSelectGroup` 还原。

## 配置写法

Petrel 认的前置组：被节点的 `dialer-proxy` 引用、**不是别的组（GLOBAL 除外）的成员、也不是规则目标**的 select / url-test / fallback 组（`frontGroupSet`）。同时被规则或别的组用到的组照旧当出口组，免得主组因为某个节点 `dialer-proxy` 指向它就从列表里消失。

| 前置组的写法 | 界面 |
|---|---|
| select 恰好包一个 url-test / fallback 组和几条前置（同 mba 12-09 的写法） | 能固定：弹层第一行「自动最快 / 自动回退」，下面每条前置一行 |
| select 只有几条前置，没有自动组 | 能切，总是固定的（没有「自动」那一行） |
| select 只包了一个自动组 | 只读：列自动组的成员 |
| 裸的 url-test / fallback 组 | 只读：写着在用哪条，切换交给 mihomo |
| 前置不是组，或组里只有一条 | 没有钮、没有弹层，和以前一样 |

例（mba 的写法，名字是示意）：

```yaml
proxy-groups:
  - { name: front-auto, type: url-test, proxies: [front-a, front-b] }
  - { name: front, type: select, proxies: [front-auto, front-a, front-b] }
proxies:
  - { name: tokyo, ..., dialer-proxy: front }
```

## Go 侧（`core/ptcore/groups.go`）

- **链路折叠**：`chainOf` 穿过组时把组换成它选中的成员，组名不进链（以前是 `ts → 叶子 → front-auto → front → 出口`，界面当成三个前置）。没有唯一选中项的组（负载均衡）留在链里。
- **出口列表**：`groupNames` 不列前置组。以前所有 select 组都列，第一个组当出口，前置组写在 PROXY 前面时连接页会把前置当成出口。
- 成员的 JSON 多一个 `front`：链路经过的前置组名（`frontGroupOf`）。
- **`Fronts()`**：前置组的 JSON 数组（`frontGroupJSON`）：`type`、`auto` / `autoType`（「自动」那一项）、`selectable`、`now`（select 选中的）、`use`（一路选中到底在用的）、`proxies`（候选）。
- **切前置**：就是 `SelectProxy(前置组, 候选名或 auto)`。关经过前置组的连接、清 DNS 缓存、`activeDNSRoutes.reconcile` 照用：dialer-proxy 的前置那一跳在连接表里是单独的一条，链里带着组名（`dns_routes_test.go` 测过前置组切换）。日志只记 `select front: closed N connections`。
- **体检**（`health.go`）：出口经前置组时，组里每条候选都跑一次 URL test，放进 `fronts`（`exitFrontCandidates`）。结论只看链上正在用的那条，弹层读数、「固定的前置不通」里「另一条是通的」靠其余的。

## 界面（`ui/model/Front.kt`、`ui/skin/shoal/ShoalFront.kt`）

- **连接页**：前置那一站写正在用的那条，右边「自动 ▾ / 固定 ▾」（固定时橄榄底），点这一站打开前置弹层；没有钮时照旧去节点页。
- **节点页**：链路底座里前置组正在用的那条，副标题「代理前置 · N 条可选」，右边延迟加同一颗钮，点开同一个弹层；小标题说明换成「前置点开可换」。出口行的副标题折掉了组名（「经 ts → 前置」）。
- **弹层**（Material 3 `ModalBottomSheet`，样式照画稿 `.sheet`）：点一行就切，弹层滑下去收起；切完强制体检一轮（tailnet 第一跳的对端换了）。仅代理模式下经 `ts` 的候选变灰、写「仅代理模式下不可用」。读数取体检的前置测速，没测到时用自动组自己的测速。候选既不经别的节点、也不是 DIRECT 时没有副文字，这一行只留标题（不留一行空的）；它正在用时「在用」单独当副文字。
- **自动换了一条**：不算毛病，三格、标签照常；链路卡底下一行说明（url-test「X 不通，挑了还通的 Y。」；fallback「X 不通，按顺序用了下一条 Y；恢复后新连接切回。」）。到前置走中继的说明优先。

## 体检结论

和「前置不通」同一级（`docs/spec/health-check.md` 的优先级里排在 tailnet 第一跳之后）：

| 情况 | 结论 | 横幅动作 | 磁贴 | 通知 |
|---|---|---|---|---|
| 固定的那条不通 | `FrontPinned`：「固定的前置不通」，写另一条通不通 | 换前置（打开弹层） | 前置不通 | 固定的前置不通 · X 不通 · Y 是通的 |
| 组里全都不通 | `FrontsAllDown`：「前置都不通」 | 看详情（换出口没用：出口都经前置） | 前置不通 | 前置都不通 · N 条前置都连不上 |
| 自动挑的那条刚断、mihomo 还没换 | 照旧 `Front`「前置不通」 | 换出口 | 前置不通 | 同以前 |
| 只有一条候选 | 照旧 `Front` | 换出口 | 前置不通 | 同以前 |

没在用的候选不通不算毛病（以前 `fronts` 里只有链上的前置，结论写的是 `fronts.any { !ok }`，现在只看链上的）。

## 验证

- Go：`groups_test.go` 的 `TestChainOf`（折叠）、`TestFrontGroupSet`、`TestSnapshotFronts`、`TestFrontCandidatesSelectOnlyWrapsAuto`；`health_test.go` 的 `TestExitFrontCandidates`。
- Kotlin：`FrontTest.kt`（结论、链路、弹层、节点页），`BridgeTest.kt` 的 `frontsParse`。
- 设备（2026-12-09，keystone 的 a35 模拟器，tailnet 待登录）：原配置只有一条前置时，界面和以前一样（没有钮，底座写「不参与切换」）。临时把配置改成「`front`（select）= [`front-auto`（url-test）, 原前置, 一条指向 TEST-NET 地址、必然不通的前置]」，出口经 `front`，测完换回原配置并核对过 sha256。
  - 连接页前置那一站出「自动 ▾」，点开弹层：自动那行写「现在用 X」，在用那条带「在用」，不通那条标「不通」。
  - 点不通那条后，日志只有 `select front: closed 3 connections`，链路换成它，钮变成橄榄底「固定」，节点页底座同样显示。
  - 换配置、切仅代理模式，VPN 重启以后仍是固定（mihomo cachefile 记住了），连接页报「前置都不通」：红框、那一站写「代理前置 · 2 条都不通」，前置名照写固定的那条。
  - 在弹层里点「自动最快」，钮回到「自动」。
  - 「固定的前置不通」（另有一条是通的）在模拟器上造不出来：仅代理模式下没有能通的候选，DIRECT 测 Google 不通。这一项只有 `FrontTest` 覆盖。
