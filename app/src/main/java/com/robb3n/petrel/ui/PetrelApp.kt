package com.robb3n.petrel.ui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import com.robb3n.petrel.BuildConfig
import com.robb3n.petrel.ConfigRepository
import com.robb3n.petrel.ConnPrefs
import com.robb3n.petrel.CoreBridge
import com.robb3n.petrel.ExitIpRepository
import com.robb3n.petrel.GroupsRepository
import com.robb3n.petrel.HealthRepository
import com.robb3n.petrel.LogExport
import com.robb3n.petrel.PetrelVpnService
import com.robb3n.petrel.TailnetHostname
import com.robb3n.petrel.TailnetRepository
import com.robb3n.petrel.TrafficRepository
import com.robb3n.petrel.UiPrefs
import com.robb3n.petrel.UnderlyingNet
import com.robb3n.petrel.applyHideRecents
import com.robb3n.petrel.copyToClipboard
import com.robb3n.petrel.restartAfterProxyToggle
import com.robb3n.petrel.ui.model.PetrelActions
import com.robb3n.petrel.ui.model.Tab
import com.robb3n.petrel.ui.model.buildConfig
import com.robb3n.petrel.ui.model.buildFrontSheet
import com.robb3n.petrel.ui.model.buildHealthPage
import com.robb3n.petrel.ui.model.buildHome
import com.robb3n.petrel.ui.model.healthApplies
import com.robb3n.petrel.ui.model.buildNodes
import com.robb3n.petrel.ui.model.buildSettings
import com.robb3n.petrel.ui.model.buildTailnet
import com.robb3n.petrel.ui.skin.Pages
import com.robb3n.petrel.ui.skin.TabPager
import com.robb3n.petrel.ui.skin.shoal.ShoalSkin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object Routes {
    /** 三个一级 tab 所在的横向 pager（[TabPager]）。 */
    const val TABS = "tabs"
    const val CONFIG = "config"
    const val SETTINGS = "settings"
    const val HEALTH = "health"
}

private const val POLL_MILLIS = 5_000L
private const val HEALTH_MILLIS = 30_000L
private const val TRAFFIC_MILLIS = 1_000L

/**
 * 导航骨架与数据汇集：一级标签（连接 / 节点 / tailnet）是 `tabs` 路由里同一个横向 pager 的三页（[TabPager]，同 Mu3ic 的主壳），
 * `config`、`settings` 是推在它上面的二级页（无底栏）。
 * 这里把 CoreBridge 与各 repository 的数据推导成界面模型（`ui/model`）、拼出动作，交给 [ShoalSkin] 去画。
 * NavController 与 [pager] 由调用方（MainActivity 的 setContent 根部，主题之外）持有。
 */
@Composable
fun PetrelApp(
    nav: NavHostController,
    pager: TabPager,
    onImportConfig: () -> Unit,
    onReplaceGeoIp: () -> Unit,
    onToggle: () -> Unit,
    onOpenLogin: () -> Unit,
    onCopyLogin: () -> Unit,
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val s by CoreBridge.state.collectAsStateWithLifecycle()
    val config by ConfigRepository.info.collectAsStateWithLifecycle()
    val import by ConfigRepository.import.collectAsStateWithLifecycle()
    val geo by ConfigRepository.geo.collectAsStateWithLifecycle()
    val geoBusy by ConfigRepository.geoBusy.collectAsStateWithLifecycle()
    val groups by GroupsRepository.groups.collectAsStateWithLifecycle()
    val fronts by GroupsRepository.fronts.collectAsStateWithLifecycle()
    val testing by GroupsRepository.testing.collectAsStateWithLifecycle()
    val tailnet by TailnetRepository.status.collectAsStateWithLifecycle()
    val tone by UiPrefs.tone.collectAsStateWithLifecycle()
    val exitIpPlace by UiPrefs.exitIp.collectAsStateWithLifecycle()
    val hideRecents by UiPrefs.hideRecents.collectAsStateWithLifecycle()
    val mode by ConnPrefs.mode.collectAsStateWithLifecycle()
    val exitIp by ExitIpRepository.current.collectAsStateWithLifecycle()
    val ipCache by ExitIpRepository.cache.collectAsStateWithLifecycle()
    val filling by ExitIpRepository.filling.collectAsStateWithLifecycle()
    val lastHealth by HealthRepository.data.collectAsStateWithLifecycle()
    val health = lastHealth.forRoute(groups)
    val traffic by TrafficRepository.now.collectAsStateWithLifecycle()
    val net by UnderlyingNet.kind.collectAsStateWithLifecycle()
    val skin = ShoalSkin
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    // 首帧返回栈还没建好时 route 是 null，当作在 tabs 上
    val onTabs = route == null || route == Routes.TABS

    // 切 tab：在二级页上先退回 tabs，再让 pager 滑过去（底栏指示器跟着 pager 走）
    fun goTab(t: Tab) {
        val r = nav.currentDestination?.route
        if (r != null && r != Routes.TABS) nav.popBackStack(Routes.TABS, inclusive = false)
        pager.select(t)
    }

    fun push(route: String) = nav.navigate(route) { launchSingleTop = true }

    // 导入失败的横幅一直显示，直到下一次导入开始或离开配置页
    DisposableEffect(nav) {
        val l = NavController.OnDestinationChangedListener { _, d, _ ->
            if (d.route != Routes.CONFIG) ConfigRepository.clearError()
        }
        nav.addOnDestinationChangedListener(l)
        onDispose { nav.removeOnDestinationChangedListener(l) }
    }

    // 从首页（首次使用的按钮）发起的导入失败时，横幅在配置页：带过去
    LaunchedEffect(import.error) {
        if (import.error != null && nav.currentDestination?.route != Routes.CONFIG) push(Routes.CONFIG)
    }

    // 进入配置页时在 IO 线程算 GeoIP 库状态。离开页面时收起横幅由上面的导航监听负责：
    // 不能放在页面的 onDispose 里，明暗切换、旋转屏幕重建 Activity 时它也会触发，横幅就丢了
    LaunchedEffect(route == Routes.CONFIG) {
        if (route == Routes.CONFIG) ConfigRepository.refreshGeo(ctx)
    }

    // 节点数据：连接页或 tailnet 标签可见（STARTED）且 tailnet 在跑时每 5 秒拉一次；tailnet 状态一变就立刻拉
    // 从连接页滑到 tailnet 时会途经节点页。只按停稳的页决定轮询，途中不重启查询。
    val polling = s.tailnetLive && onTabs && when (pager.tabs[pager.state.settledPage]) {
        Tab.Home, Tab.Tailnet -> true
        Tab.Nodes -> false
    }
    LaunchedEffect(polling, s.tailnet) {
        if (!polling) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                TailnetRepository.refresh()
                delay(POLL_MILLIS)
            }
        }
    }

    // 链路体检（docs/spec/health-check.md）：界面可见（STARTED）且体检适用时每 30 秒一轮（含当前出站的探测），回到前台立刻一轮。
    // 只在前台定时做；后台只有连上、切网之后 Go 侧自己测一轮。25 秒内测过的 Go 侧会跳过
    val healthOn = healthApplies(s)
    LaunchedEffect(healthOn) {
        if (!healthOn) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                HealthRepository.check(force = false)
                delay(HEALTH_MILLIS)
            }
        }
    }
    // 仅 tailnet、tailnet 没 Running 时没有体检：当前出站照旧 30 秒探一次（仅代理里也要有出口延迟）
    LaunchedEffect(s.running, healthOn) {
        if (!s.running || healthOn) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                GroupsRepository.probeSelected()
                delay(HEALTH_MILLIS)
            }
        }
    }

    // 「N 秒前」与上下行：连接页停稳、界面可见、VPN 在跑时每秒走一次
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val onHome = onTabs && pager.tabs[pager.state.settledPage] == Tab.Home
    LaunchedEffect(onHome, s.running) {
        if (!onHome || !s.running) {
            TrafficRepository.clear()
            return@LaunchedEffect
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                TrafficRepository.sample()
                delay(TRAFFIC_MILLIS)
            }
        }
    }

    // 非连接页的 tab 上按返回 = 回连接页；连接页再按返回才退出（同 Mu3ic）
    BackHandler(enabled = onTabs && pager.current != Tab.Home) { pager.select(Tab.Home) }

    // 前置弹层（docs/spec/front-picker.md）开着时是前置组名
    var frontSheet by rememberSaveable { mutableStateOf<String?>(null) }

    // 本机在 tailnet 里的节点名：首次注册前就要显示（待批准那一行），文件很小，组合期读一次
    val hostname = remember { TailnetHostname.get(ctx) }
    val actions = remember(nav, pager) {
        PetrelActions(
            toggle = onToggle,
            importConfig = onImportConfig,
            replaceGeoIp = onReplaceGeoIp,
            select = { group, node ->
                GroupsRepository.select(group, node, onError = { msg ->
                    Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, "切换失败：$msg", Toast.LENGTH_SHORT).show() }
                })
            },
            testDelay = GroupsRepository::testDelay,
            openHealth = { push(Routes.HEALTH) },
            recheck = { HealthRepository.check(force = true) },
            refresh = GroupsRepository::refresh,
            logout = {
                scope.launch {
                    runCatching { TailnetRepository.logout() }.onFailure {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(ctx, "登出失败：${it.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            openLogin = onOpenLogin,
            copyLogin = onCopyLogin,
            copyAddress = { ip -> copyToClipboard(ctx, "tailnet address", ip, "已复制地址") },
            copyExitIp = { ip -> copyToClipboard(ctx, "exit IP", ip, "已复制出口 IP") },
            exportLogs = { scope.launch { LogExport.share(ctx) } },
            setTone = UiPrefs::setTone,
            setExitIpPlace = UiPrefs::setExitIp,
            // VPN 开着时改模式：重启服务生效（服务在 worker 上看 running，没在跑就什么也不做）
            setTailnetOn = { on -> if (ConnPrefs.setTailnet(on) && CoreBridge.state.value.active) PetrelVpnService.restart(ctx) },
            // 没有配置时拨开代理只存偏好、不重启（restartAfterProxyToggle）；设置页的说明提示先导入配置（SettingsUi.modeNote）
            setProxyOn = { on ->
                val restart = ConnPrefs.setProxy(on) &&
                    restartAfterProxyToggle(CoreBridge.state.value, ConnPrefs.mode.value, ConfigRepository.info.value.present)
                if (restart) PetrelVpnService.restart(ctx)
            },
            setHideRecents = { on ->
                UiPrefs.setHideRecents(on)
                applyHideRecents(ctx, on)
            },
            openNodes = { goTab(Tab.Nodes) },
            openTailnet = { goTab(Tab.Tailnet) },
            openConfig = { push(Routes.CONFIG) },
            openSettings = { push(Routes.SETTINGS) },
            back = { nav.popBackStack() },
            openTab = ::goTab,
            openFront = { group -> frontSheet = group },
            closeFront = { frontSheet = null },
            // 切前置后链上 tailnet 第一跳的对端换了：马上体检一轮，连接页的读数跟着换
            selectFront = { group, node ->
                GroupsRepository.select(
                    group, node,
                    onError = { msg -> Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, "切换失败：$msg", Toast.LENGTH_SHORT).show() } },
                    onDone = { HealthRepository.check(force = true) },
                )
            },
        )
    }

    skin.Shell(tabs = if (onTabs) pager else null) {
        NavHost(nav, startDestination = Routes.TABS) {
            composable(Routes.TABS) {
                pager.Pages(Modifier.fillMaxSize()) { tab ->
                    when (tab) {
                        Tab.Home -> skin.Home(
                            remember(s, config, import, groups, fronts, tailnet, testing, mode, exitIp, exitIpPlace, hideRecents, health, traffic, net, now) {
                                buildHome(
                                    s, config, import, groups, tailnet, hostname, testing,
                                    prefMode = mode, exitIp = exitIp, place = exitIpPlace, hideRecents = hideRecents,
                                    health = health, traffic = traffic, net = net, now = now, fronts = fronts,
                                )
                            },
                            actions,
                        )
                        Tab.Nodes -> skin.Nodes(
                            remember(s, groups, fronts, testing, ipCache, filling, health) { buildNodes(s, groups, testing, ipCache, filling, health, fronts) },
                            actions,
                        )
                        Tab.Tailnet -> skin.Tailnet(remember(s, tailnet) { buildTailnet(s, tailnet, hostname) }, actions)
                    }
                }
            }
            composable(Routes.CONFIG) {
                skin.Config(remember(config, import, geo, geoBusy) { buildConfig(config, import, geo, geoBusy) }, actions)
            }
            composable(Routes.HEALTH) {
                skin.Health(remember(s, health, groups) { buildHealthPage(s, health, groups) }, actions)
            }
            composable(Routes.SETTINGS) {
                skin.Settings(
                    remember(mode, tone, exitIpPlace, config) {
                        buildSettings(mode, tone, exitIpPlace, BuildConfig.VERSION_NAME, config)
                    },
                    actions,
                )
            }
        }
        // 前置弹层：ModalBottomSheet 是单独的窗口，盖在底栏与各页之上。前置组没了（断开、换了配置）就收起
        frontSheet?.let { group ->
            val tailnetOn = (s.mode ?: mode).tailnetOn
            val sheet = remember(group, groups, fronts, health, tailnetOn) { buildFrontSheet(group, groups, fronts, health, tailnetOn) }
            if (sheet != null) skin.FrontSheet(sheet, actions) else LaunchedEffect(group) { frontSheet = null }
        }
    }
}
