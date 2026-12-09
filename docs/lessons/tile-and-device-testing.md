# Lessons — 磁贴冷启动、首次登录与 ColorOS 真机调试

来源：首个原型（`av:dllg404i`）在一加 12（PJD110，ColorOS 16 / Android 16 / API 36）上的实测。

## 2026-10-09：点击后保持快捷设置面板展开

用户确认的交互要求：连接与断开只更新磁贴状态，面板保持展开，底下的 App 不跳回桌面。此前为了自动生成最近任务卡片，已授权的启动分支调用 `startActivityAndCollapse`，透明 `TileLaunchActivity` 又执行 `moveTaskToBack`；因此收起面板是代码主动触发的结果。

已授权分支改为在 `onClick` 直接调用 `PetrelVpnService.start`，停止分支保持直接停止；状态继续由面板监听期的 StateFlow 更新。只有需要 VPN 授权时才使用 `startActivityAndCollapse`。后台启动若被系统拒绝，记录异常类型并给出可见错误，不回退到会切换界面的 Activity。既有任务卡片保留，已移除的卡片不自动重建；这是优先满足面板不收起的行为选择。旧 Activity 保留兼容旧任务，以下透明入口与任务栈验证均属历史方案，不能作为当前正常磁贴启动路径。

实测：一加 12 上使用 `input tap` 点击面板内真实磁贴，完成连接 → 断开 → 再连接，以及 force-stop 后展开面板冷启动。四种状态均保持 `NotificationShade` 焦点，底下始终是系统设置 Activity；TUN 与磁贴开启 / 关闭一致，连接与冷启动后 Google 返回 204。force-stop 前后既有 Petrel 最近任务卡片均在，原 YAML 哈希未变，仍选 IIJ，无本包崩溃。独立 Android 15 模拟器验证首次点击正常打开 VPN 授权弹框、取消后保持关闭；授权后无配置的启动失败也不收起面板，磁贴回到未连接。104 项 JVM 测试与构建、双设备 smoke 通过；模拟器未配置 tailnet，测试结束后删除。锁屏场景与其他 ROM 本次未测。

Android 的 [Quick Settings 官方说明](https://developer.android.com/develop/ui/views/quicksettings-tiles) 允许点击触发后台工作；能否实际启动前台服务仍以目标 Android / ROM 实测为准，不能仅凭编译通过推断。

## 磁贴冷启动：直接起前台服务就能走通

- `am force-stop com.robb3n.petrel` 之后，用 `cmd statusbar click-tile com.robb3n.petrel/.PetrelTileService` 点磁贴，日志是 `tile: started vpn service directly`：从 TileService 直接 `startForegroundService` 没有被系统拒绝，不需要走透明 `TileLaunchActivity` 那条退路。约 4 秒后 tailnet 回到 Running，代理和 tailnet 探针都通。
- force-stop 之后进程几乎立刻又出现了。磁贴已经加到状态栏时，SystemUI 会重新绑定 TileService，把进程拉起来。所以「冷启动」时 App 进程其实已经在，只是服务没起。
- 系统对这次启动的记录是 `ActivityManager: Background started FGS: Allowed [callingPackage: com.robb3n.petrel; … uidState: CEM …]`：从磁贴在后台起前台服务被明确放行。
- 在 VPN 运行时强制停止 App，然后立刻 `click-tile`，这次点击会落空：服务没被拉起，也没有 `tile:` 日志。原因是快捷面板没展开时，SystemUI 还没重新绑定磁贴服务。先 `cmd statusbar expand-settings` 等 2–3 秒再点就正常。真实操作（下拉面板再点）天然会先绑定，脚本模拟时要补上展开这一步。
- `click-tile` 是模拟点击，真实手指点击可能不一样，最终以人亲手操作为准。
- 走直起路径时最近任务里没有卡片（`dumpsys activity recents` 里没有本包）。后来改成一律经透明 Activity 起服务，见下文「最近任务卡片」。
- 先要 `cmd statusbar add-tile <组件>` 把磁贴加到状态栏，`click-tile` 才有对象可点。

## 首次 tailnet 登录要在 Mac 上批准

tsnet 第一次启动时会打出登录链接（logcat 里的 `tailnet login URL: …`），App 界面上也有按钮。但 tailnet 没通之前代理不可用，手机上打不开需要 Google 等第三方登录的页面。所以把链接拿到 mba 上 `open`，由人在 Mac 浏览器里批准。批准之后 tsnet 状态写在 `files/tsnet/`：覆盖安装会保留它，不用再登录；卸载会丢掉。

## ColorOS 不让 adb 代授权限

- `pm grant … POST_NOTIFICATIONS` 报缺 `GRANT_RUNTIME_PERMISSIONS`；`appops set … ACTIVATE_VPN allow` 报缺 `MANAGE_APP_OPS_MODES`。VPN 授权弹框和通知权限只能人在手机上点。
- `debuggerd -j` 要 root。`run-as … kill -3` 能触发 Java 栈转储，但栈写进 `tombstoned`，没有 root 读不到。

## 其它

- 手机 shell（uid 2000）的流量也走 tun0（在 VPN 的 uid 范围里），所以 `adb shell curl` 可以直接做端到端验证，不用开浏览器。
- logcat 里每 3 秒会出现一批 `avc: denied { bind }`：网卡枚举想用 netlink，Android 11 起普通 App 不允许，mihomo 的 `anet` 会兜底，不影响功能，但会占日志。
- mihomo 的日志订阅会收到所有级别的日志（包括 debug 级的逐条 DNS 记录）。不按配置的 `log-level` 过滤就全转进 logcat 的话，会把缓冲区冲掉，logd 还会优先裁掉日志最多的 uid。tsnet 的 `[v1]` / `[v2]` 细节日志同样要丢掉。
- 本机构建出的 debug 包可以直接覆盖安装到真机，前提是本机的 debug key 和 keystone 是同一把（见 Mu3ic 的 AGENTS.md）。

## 最近任务卡片：磁贴一律经透明 TileLaunchActivity

方案先在 keystone 上的 a35 模拟器（Android 15，AOSP 系统界面）上走通，ColorOS 真机的结果见下文「ColorOS 真机补测」。

走通的方案：
- `PetrelTileService.onClick` 在未运行且已授权时，经 `startActivityAndCollapse(PendingIntent)` 拉起 `TileLaunchActivity`（透明主题、默认 affinity、不加 `excludeFromRecents` 和 `noHistory`；intent 带 `CLEAR_TOP | SINGLE_TOP`，原因见下文「ColorOS 真机补测」）。它 `onCreate` 里 `PetrelVpnService.start()` 加 `moveTaskToBack(true)`，不 finish；任务回到前台时启动 `MainActivity`（`FLAG_ACTIVITY_REORDER_TO_FRONT`）再 finish 自己。
- 模拟器上 `force-stop` 之后展开快捷设置、`click-tile`：日志依次是 `tile: launching TileLaunchActivity`、`tile launch: starting vpn from activity`、`moveTaskToBack`；`dumpsys activity recents` 里有本包的任务（root 是 `TileLaunchActivity`）；截屏是桌面，没有 Petrel 界面；VPN 起来了。
- 点桌面图标：系统把任务带回前台，`TileLaunchActivity.onRestart` 把 `MainActivity` 提到前台，截屏是主界面；返回键回桌面。
- 任务里本来就有 `MainActivity` 时：磁贴拉起后整个任务退到后台，点图标回来显示 `MainActivity`；栈里只剩一个 `MainActivity`，返回键直接回桌面，不会再弹出 `TileLaunchActivity`。
- 停止后再次从磁贴启动，同样走通，没有残留的重复任务。

没有试的退路：「磁贴拉起 `MainActivity` 并带 `EXTRA_BACKGROUND`，`setContent` 前 `moveTaskToBack`」。首选方案在模拟器上已经成立，所以没实现；如果 ColorOS 不给透明 Activity 留卡片再回头试。

### ColorOS 真机补测（2026-10-03，一加 12，`cab8da1` 的 debug 包）

磁贴操作用的是 `click-tile` 模拟点击，最近任务里的操作是 `input tap` / `input swipe` 点真实界面：
- `force-stop` 后展开面板点磁贴：VPN 起来，桌面不出界面，`dumpsys activity recents` 里有本包任务，最近任务界面有「Petrel」卡片。**缩略图是全黑的**：透明的 `TileLaunchActivity` 没画过一帧，系统没有可用的截图。功能不受影响。
- 点卡片：回到 `MainActivity`，显示「已连接」。
- 卡片没上锁时，点「清除」或上划卡片：进程、VPN、通知、卡片都没了（ColorOS 的清除就是 force-stop）。之后磁贴显示「关闭」，状态如实。
- 卡片菜单（「…」→「锁定」）锁定后点「清除」：进程、VPN、卡片都还在，45 秒后再看仍在。锁定的卡片上划也不会被杀。
- **修过的 bug：任务还留在最近任务里时，从磁贴「停止」再「启动」，VPN 不会起来，只弹出主界面**；被别的 VPN 顶掉之后再点磁贴也一样。a35 上能走通，ColorOS 上不行。原因：磁贴只带 `FLAG_ACTIVITY_NEW_TASK` 启动 `TileLaunchActivity`，而已有任务的 base intent 就是它，系统于是只把旧任务带回前台（`START … result code=2`），不建新实例。旧实例走的是 `onRestart`，那里只切到 `MainActivity`，不起服务。
  - 修法：磁贴的 intent 加 `CLEAR_TOP | SINGLE_TOP`。栈里还有 `TileLaunchActivity` 时，清掉它上面的界面并投递 `onNewIntent`；栈里没有时，在任务顶上新建一个，走 `onCreate`。旧实例会同时收到 `onNewIntent` 和 `onRestart`，两者先后不固定，所以只做标记，到 `onResume` 再决定：收到过 `onNewIntent` 就起服务，否则切到主界面。
- **修过的 bug：在主界面按返回键退出后，任务里没有 Activity 了，卡片却还在，这时点卡片只会闪回桌面。** 原因：系统用任务的 base intent 重建 `TileLaunchActivity`，又走了一遍起服务加退后台。从最近任务重建的 intent 带 `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`，`onCreate` 看到它就直接切到主界面。
- 修完后在真机和 a35 上各跑了 12 个场景，结果都正确：冷启动；栈里只有 Tile、只有 Main、主界面在前台、任务为空这几种情况下的磁贴停止再启动；点卡片；点桌面图标；按返回键。每一步都核对 VPN、前台服务、焦点窗口和任务栈。
- **修过的 bug：从通知进主界面后按返回，退不出去。** 磁贴冷启动后任务是 `[TileLaunch]`，点「已连接」通知把 `MainActivity` 叠上去成 `[TileLaunch, Main]`。按返回结束 Main 后，`TileLaunchActivity` 走 `onRestart` → `onResume`，又切回主界面。12 个场景里没有「从通知进入」。修法：`MainActivity` 不是任务根时，返回键把整个任务退到后台（`moveTaskToBack(true)`），不结束自己；这个回调最先注册，界面里的导航返回栈先处理。
- 2026-10-05 复测（一加 12，v0.1.0 回火的工作树）：force-stop 后展开面板点磁贴，1 秒内服务起来，桌面不出界面，任务栈 `[TileLaunch]`，最近任务有卡片。点通知后是 `[TileLaunch, Main]`、主界面在前台；按返回回到桌面，4 秒后仍在桌面，卡片还在。点桌面图标回到主界面，再按返回也回桌面。任务还在时用磁贴先停再开，各 1 秒内生效。a35 上同样走通，那边还验过主界面是任务根时，按返回同样回到桌面。
- `click-tile` 紧跟在 `input keyevent HOME` 后面（相隔不到 100 ms）时，回桌面的转场还没结束，系统会中止这次启动：日志是 `Abort TransitionRecord … of invisible launch ActivityRecord{… TileLaunchActivity}`，Activity 只留下一条没绑进程的记录（`app=null`），VPN 不起来。等几秒、先 `expand-settings` 再点就正常。真人不会这么快，这是脚本的时序问题，不是 App 的 bug。

### 被官方 Tailscale 顶掉（真机）

打开官方 App 连接（它的磁贴点了没反应：进程被 ColorOS 冻结）：两边之前都授权过，所以没有弹框，Tailscale 直接接管 tun0。Petrel 这边服务停止、通知撤掉、磁贴显示「关闭」，没有自动重连。断开并 force-stop Tailscale 之后，在 Petrel 主界面点「连接」不需要重新授权就能起来。

2026-10-05 复测：Tailscale 在 App 里把开关关掉再打开，就会接管 VPN，Petrel 记 `vpn revoked by system`，状态整个复位（`tailnet` 为 `Stopped`、`tailnetIPs` 为空）。这时 Tailscale 还连着，直接点 Petrel 的磁贴，走的是 `TileLaunchActivity` 起服务，不走授权分支：Android 16 上授权过一次的 App 被顶掉后，`VpnService.prepare()` 仍返回 null（预授权记在 appops 的 `ACTIVATE_VPN` 里）。Petrel 于是直接把 VPN 抢回来，Tailscale 被顶掉。所以「被顶掉 → 点磁贴 → 授权弹框」这条路，只在从没授权过、或在系统设置里撤销了授权时才会走到。

磁贴的授权分支与通知、系统 VPN 设置入口各用各的 requestCode（`RequestCodes`）。PendingIntent 只按组件、action、data 和 requestCode 区分记录，extras 不参与比较。以前三处都是 0，磁贴那条带着 `EXTRA_START` 又用了 `FLAG_UPDATE_CURRENT`，会把这个 extra 写进通知与系统设置入口共用的那条记录，之后点它们就可能悄悄起 VPN。a35 上撤销授权（`appops set … ACTIVATE_VPN ignore`）后点磁贴，`dumpsys activity intents` 里授权入口是单独一条（requestCode 2，`(has extras)`），通知（0）和系统设置入口（1）都没有 extras；取消弹框后日志是 `VPN 授权被拒绝`，VPN 保持关闭。真机上没有撤销授权去复测：adb 撤销后只能人亲手点弹框才能恢复。

锁屏下的坑：
- 真机息屏加密码锁屏时 `cmd statusbar click-tile` 只会走到 `tile: launching TileLaunchActivity`，Activity 没起来，VPN 不会启动（`startActivityAndCollapse` 被锁屏挡住）。这是 `click-tile` 的模拟点击；真人在锁屏上点磁贴，系统会先要求解锁。直接 `startForegroundService` 的旧路径在锁屏下是否更宽松，没有对比测过。真机测试前先解锁并保持亮屏。

## 磁贴图标要在代码里显式设置

2026-10-05 换了 App 图标（`ic_tile.xml` 从桥形换成「合流」）之后，覆盖安装到一加 12 上，快捷面板里的 Petrel 磁贴仍然是旧的桥形。新包里的资源已经换了，通知小图标也用同一个资源。原因是磁贴图标只在 manifest 的 `android:icon` 里声明，`refresh()` 从不设 `tile.icon`，而 SystemUI 覆盖安装后继续用缓存的默认图标。修法：`refresh()` 里每次都设 `tile.icon = Icon.createWithResource(this, R.drawable.ic_tile)`。装上后展开面板，图标立刻换成新的，不用移除再重新添加磁贴。

## 磁贴文案要在面板展开期间订阅状态

面板展开时磁贴一直处于监听状态，`TileService.requestListeningState` 不会再触发 `onStartListening`。原来只在 `onStartListening` 里刷新，结果在面板上点磁贴停止后，副标题还停在「待登录」，实际 VPN 已停。现在 `onStartListening` 起协程订阅 `CoreBridge.state`，`onStopListening` 取消。模拟器上验证：展开面板点停止，副标题立刻变「未连接」。

## 被别的 VPN 顶掉

模拟器上用一个只含 `VpnService` 的最小测试 App（`prepare` 加 `establish`，`appops set <pkg> ACTIVATE_VPN allow` 免弹框）顶掉 Petrel：
- logcat：`vpn revoked by system`、`state {"vpn":"stopped",…}`、`vpn stopped`。
- 常驻通知消失，系统里只剩测试 App 的 VPN；磁贴副标题「未连接」；之后没有自动重连。
- `appops set com.robb3n.petrel ACTIVATE_VPN deny` 不会触发 `onRevoke`，不能拿来模拟。
- 真机上用官方 Tailscale 顶掉的结果见上文「被官方 Tailscale 顶掉（真机）」。

## 始终开启的 VPN 与开机

模拟器上（无锁屏）：`settings put secure always_on_vpn_app com.robb3n.petrel`、`always_on_vpn_lockdown 0` 后 `adb reboot`：
- 开机完成后系统自行拉起 `PetrelVpnService`：`Start proc … for service {…PetrelVpnService}`，随后 `Background started FGS: Allowed [callingPackage: android; … intent: act=android.net.VpnService]`；`vpn started`，系统里出现 Petrel 的 VPN。
- 开着「始终开启」时按磁贴停止：`tile: stop` → `vpn stopped`，之后 3、13、38 秒各看一次，VPN 都没有被系统重新拉起，通知消失。
- 覆盖安装（`install -r`）会杀进程，系统随后自动把 VPN 重新拉起来。
- 没有验证：真机（ColorOS）开机并解锁后的拉起；未解锁时（`files/` 在 credential-encrypted 存储里读不到）会发生什么；lockdown。这几项都需要在真机上补测。

## 模拟器上授权 VPN 与通知权限

a35（google_apis 镜像）上 `appops set com.robb3n.petrel ACTIVATE_VPN allow` 和 `pm grant com.robb3n.petrel android.permission.POST_NOTIFICATIONS` 都可以直接用，不用点系统弹框。真机（ColorOS）不行，见上文。

## 在模拟器上测通知按钮

- 通知默认折叠，按钮在展开后才有：`cmd statusbar expand-notifications`，用 `uiautomator dump` 找到 Petrel 通知右侧的展开箭头点开，再找文本为「复制登录链接」的节点点它。
- tsnet 的登录链接要等一会儿才会出现（模拟器上约 25 秒，期间通知只有「断开」一个按钮）。
- 日志里的 `state {…}` 行不再带完整登录链接（`loginURL` 记为 `<set>`）；Go 层的 `tailnet login URL: …` 仍会打印链接，这是上文「首次 tailnet 登录」取链接的办法。

## Activity 重建会重放启动 intent

- **现象**：进程被杀后点最近任务卡片，或者 Activity 在后台时切了明暗（configuration change），系统用**原来的 intent** 加 `savedInstanceState` 重建 Activity，而且 intent **不带** `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`（那个标志只出现在从最近任务发起的全新启动上）。`TileLaunchActivity.onCreate` 于是走 `startFromTile()`、`MainActivity.onCreate` 走 `handleStartExtra()`，悄悄把人刚关掉的 VPN 又打开了。
- **判断方式**：重建一定带非 null 的 `savedInstanceState`，而磁贴、`EXTRA_START` 的全新启动一定是 null。所以：
  - `TileLaunchActivity.onCreate`：`savedInstanceState != null` 或 `LAUNCHED_FROM_HISTORY` 都走 `showMain()`。
  - `MainActivity.onCreate`：`savedInstanceState == null` 才处理 `EXTRA_START`。
  - 已经存活的实例收到的新磁贴请求走 `onNewIntent`，不受影响。
- 回归：改这两个 Activity 之后要把上文「修完后……12 个场景」重跑一遍，并补一条：VPN 关着时切明暗（Activity 在后台）、或杀进程后点卡片，VPN 必须保持关闭。

## 隐藏后台（`excludeFromRecents`）在 ColorOS 上要先锁定卡片

2026-10-12，`963399b` 之上的工作树：连接页加了「隐藏后台」开关（`UiPrefs.hideRecents`，默认关），用 `ActivityManager.AppTask.setExcludeFromRecents` 把任务标成不进最近任务。想要的是李跳跳那种「前台服务防杀 + 隐藏后台防清理」。

机制本身成立（a35b 与一加 12 都验过）：
- 打开开关后任务的 base intent 多出 `0x00800000`（`FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`）。App 还在前台时任务仍在 `dumpsys activity recents` 的 `Visible recent tasks` 里（系统照例让当前任务可见）；回桌面后就不在了，ColorOS 的多任务界面里也没有卡片。任务本身还在，点桌面图标回到同一个任务。
- 标记记在任务上：后台杀进程（`am kill`）再点图标，标记还在；`MainActivity.onResume` 每次再落一遍，兜住新建任务和 base intent 被换掉的情况。关掉开关，标记清掉，卡片回来。
- 隐藏着的时候 VPN 照常：前台服务、TUN 都在，Google 返回 204。

**但在一加 12（ColorOS 16）上，多任务界面的「清除」照样杀掉隐藏的 Petrel。** 当时任务已隐藏、VPN 在跑（前台服务）。系统日志是 `Force stopping com.robb3n.petrel … o-stop(2)`，落盘日志里下一次进程启动记的死因是 `REASON_OTHER … importance=125 … due to o-stop(2)`；清除之后任务也没了，VPN、通知一起消失，Petrel 自己没有记 `vpn stopped`（来不及）。同一时刻其它可见任务从 7 个变成 1 个，对得上是一次「清除」。

所以 ColorOS 的清除是按包 force-stop，不看任务在不在最近任务里；前台服务也挡不住（上文「ColorOS 真机补测」里没上锁的卡片同样是连 VPN 一起杀）。单靠隐藏反而更糟：没有卡片就没法上锁。

**先锁定卡片、再打开隐藏，就扛得住。** 人在手机上照这个顺序做了一遍（开关关着时卡片可见 → 卡片菜单「锁定」→ 打开「隐藏后台」→ 回桌面 → 点「清除」）：17:06:00 那次清除 force-stop 了 4 个包（其中一个同样带前台服务），没有 Petrel；Petrel 的 pid 没变，前台服务、TUN 都在，Google 204，任务仍在、仍不可见，落盘日志里没有新的进程启动。可见锁不随卡片隐藏而失效。各一次试验，没有重复。

所以界面上的说明写的是「先锁定卡片再打开」。没有验的：锁在重启手机、覆盖安装、任务被系统回收重建之后还在不在；ColorOS 把锁记在哪（按包还是按任务）没查到。锁要是丢了，得先关掉隐藏让卡片出来才能重新锁。

顺带的教训：真机上人可能正拿着手机在用。这次脚本按上一张截图的坐标去点「清除」时，人已经自己清过一次，多任务界面是空的。点之前要重新看一眼当前界面（`uiautomator dump` 取控件 bounds 比照坐标可靠；`adb shell` 在 `ssh … bash -s` 的 heredoc 里要接 `</dev/null`，否则会把脚本剩下的部分吃掉）。

## 华为 EMUI：覆盖安装后磁贴点不动

2026-12-09，华为 NAM-AL00（Android 12 / API 31），`scripts/local-deploy.sh` 覆盖安装 0.2.0-dev.35。装之前 VPN 开着，脚本装完点磁贴，30 秒内没起来（`VPN：not restored（点了快捷开关，30 秒内没起来）`）。

- 系统日志：装包时进程被杀，SystemUI 的 `TileLifecycleManager` 记 `onServiceDisconnected`、`Unbinding service`，之后不再绑定。此后每次 `click-tile` 都是 `onClick … mWrapper=null`，接着 `handleDeath … retry=true, mBound=false`；点击没送到 Petrel，没有 `tile:` 日志。
- 试过不管用的（各一次）：
  - 先 `cmd statusbar expand-settings` 等 3 秒再点：面板里别家的磁贴照常绑定，Petrel 的仍是 `mWrapper=null`；
  - 先打开 App（会调 `requestListeningState`）再回桌面，展开面板再点。
- 管用的：打开 App 点连接页的开关，VPN 立刻起来。
- 没验的：
  - 真人手指在面板上点是不是也落空（走同一段 SystemUI 代码，推断一样）；
  - 过一阵或重启手机后会不会重新绑定；
  - `remove-tile` 再 `add-tile` 能不能恢复（会打乱人排好的磁贴位置，没试）。
- 部署脚本没改。在华为上部署、装之前 VPN 开着时，装完从 App 的开关打开。
- 2026-12-09 下午第二次覆盖安装（0.2.0-dev.38）现象相同。手动用 `am start -n com.robb3n.petrel/.MainActivity --ez com.robb3n.petrel.EXTRA_START true` 拉起，12 秒内 VPN 已连上、tailnet Running（华为上试过一次）。
- 之后 `scripts/local-deploy.sh` 把它做成了兜底（`start_from_app`）：点磁贴 30 秒没起来，且屏幕亮着、前台是默认桌面时，从 App 拉起，起来后还停在 Petrel 就按 HOME 退回桌面；不满足就照旧报 `not restored` 并写明原因。兜底这段在模拟器上验过（临时副本跳过点磁贴）；华为上还没跑过，下次接上华为、开着 VPN 部署时看「VPN：」那行是不是 `restored（快捷开关没反应，从 App 拉起）`。
