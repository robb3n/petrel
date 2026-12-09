package com.robb3n.petrel

import android.net.NetworkCapabilities
import com.robb3n.petrel.core.ptcore.Ptcore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 体检一项的一次样本：成没成、耗时（失败为 0）。 */
data class HealthSample(val ok: Boolean, val ms: Int)

/** 体检失败的种类，见 core/ptcore/health.go 的 errTimeout / errStatus / errDial。 */
enum class CheckErr { None, Timeout, Status, Dial }

/**
 * 体检一项的本轮结果。[rule] / [payload] / [chain] 是这次请求在 mihomo 连接表里的记录（只有经规则引擎的国内、海外两项有），
 * [chain] 从外到里：组在前、实际节点在后。[hist] 是最近 5 次，旧的在前。
 */
data class HealthCheck(
    val ok: Boolean,
    val ms: Int,
    val code: Int = 0,
    val err: CheckErr = CheckErr.None,
    val rule: String = "",
    val payload: String = "",
    val chain: List<String> = emptyList(),
    val hist: List<HealthSample> = emptyList(),
)

/** 到前置所在 tailnet 节点的那一跳：[path] 为 null 表示在 tailnet 里没找到那台。 */
data class TailnetHop(val check: HealthCheck, val peer: String, val path: PeerPath?, val relay: String, val viaExit: Boolean = false)

/** 当前出口链路上一个前置自己的测速；出口经前置组时，组里每条候选都有一条（docs/spec/front-picker.md）。 */
data class FrontResult(val name: String, val ok: Boolean, val ms: Int, val viaExit: Boolean = false) {
    val reachable: Boolean get() = ok || viaExit
}

/** 最近一轮链路体检（docs/spec/health-check.md）。[at] 是测完的时刻（毫秒），没测过为 0。 */
data class HealthData(
    val checking: Boolean = false,
    val at: Long = 0,
    val domestic: HealthCheck? = null,
    val proxy: HealthCheck? = null,
    val overseas: HealthCheck? = null,
    val tailnet: TailnetHop? = null,
    val baseline: HealthCheck? = null,
    val fronts: List<FrontResult> = emptyList(),
) {
    /** 选择已经改变时，等待新路径的体检，尤其不能把旧路径的成功借给另一条前置。 */
    fun forRoute(groups: List<ProxyGroupUi>): HealthData {
        val measured = proxy?.chain.orEmpty()
        return if (measured.isEmpty() || measured == exitLeaf(groups)?.chain) this else EMPTY.copy(checking = checking)
    }

    companion object {
        val EMPTY = HealthData()
    }
}

/**
 * 链路体检的数据：跟随 CoreBridge.state 的 healthRev，VPN 不在 running 时清空。
 * 什么时候测由 Go 侧与界面决定：开 VPN 后、切网后、首页刷新后 Go 自己测一轮；界面在前台时每 30 秒调一次 [check]。
 */
object HealthRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _data = MutableStateFlow(HealthData.EMPTY)
    val data: StateFlow<HealthData> = _data

    @Volatile private var started = false

    /** 幂等，由 Application 调用一次。 */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch {
            CoreBridge.state
                .map { if (it.running) it.healthRev else -1 }
                .distinctUntilChanged()
                .collect { rev -> if (rev < 0) _data.value = HealthData.EMPTY else reload() }
        }
    }

    private fun reload() {
        // 体检结果带着节点名与规则（配置内容），解析失败也只记类名
        val parsed = runCatching { parse(Ptcore.health()) }
            .onFailure { PLog.w("health failed: ${it.javaClass.simpleName}") }
            .getOrNull() ?: return
        _data.value = parsed
    }

    /**
     * 跑一轮体检（阻塞的 Go 调用放在 IO 上）。[force] 为 false 时 Go 侧跳过 25 秒内测过的；
     * 一轮进行中再强制请求，Go 侧测完那一轮紧接着再测一轮。仅 tailnet 与 tailnet 没 Running 时什么也不做。
     */
    fun check(force: Boolean) {
        scope.launch {
            runCatching { Ptcore.checkHealth(force) }.onFailure { PLog.w("health check failed: ${it.javaClass.simpleName}") }
        }
    }

    internal fun parse(json: String): HealthData {
        val o = JSONObject(json)
        val fronts = o.optJSONArray("fronts") ?: JSONArray()
        return HealthData(
            checking = o.optBoolean("checking"),
            at = o.optLong("at"),
            domestic = o.optJSONObject("domestic")?.let(::check),
            proxy = o.optJSONObject("proxy")?.let(::check),
            overseas = o.optJSONObject("overseas")?.let(::check),
            tailnet = o.optJSONObject("tailnet")?.let { t ->
                TailnetHop(
                    check = check(t),
                    peer = t.optString("peer"),
                    path = when (t.optString("path")) {
                        "direct" -> PeerPath.Direct
                        "relay" -> PeerPath.Relay
                        "peer-relay" -> PeerPath.PeerRelay
                        "idle" -> PeerPath.Idle
                        "offline" -> PeerPath.Offline
                        else -> null
                    },
                    relay = t.optString("relay"),
                    viaExit = t.optBoolean("viaExit"),
                )
            },
            baseline = o.optJSONObject("baseline")?.let(::check),
            fronts = List(fronts.length()) { i ->
                val f = fronts.getJSONObject(i)
                FrontResult(f.optString("name"), f.optBoolean("ok"), f.optInt("ms"), f.optBoolean("viaExit"))
            },
        )
    }

    private fun check(o: JSONObject): HealthCheck {
        val chain = o.optJSONArray("chain") ?: JSONArray()
        val hist = o.optJSONArray("hist") ?: JSONArray()
        return HealthCheck(
            ok = o.optBoolean("ok"),
            ms = o.optInt("ms"),
            code = o.optInt("code"),
            err = when (o.optString("err")) {
                "timeout" -> CheckErr.Timeout
                "status" -> CheckErr.Status
                "dial" -> CheckErr.Dial
                else -> CheckErr.None
            },
            rule = o.optString("rule"),
            payload = o.optString("payload"),
            chain = List(chain.length()) { chain.getString(it) },
            hist = List(hist.length()) { i -> hist.getJSONObject(i).let { HealthSample(it.optBoolean("ok"), it.optInt("ms")) } },
        )
    }
}

/** mihomo 此刻的上下行速率（字节/秒）。 */
data class Traffic(val up: Long, val down: Long)

/** 连接页「当前链路」卡底下的上行 / 下行：界面可见时每秒取一次（[sample]），离开时不取。 */
object TrafficRepository {
    private val _now = MutableStateFlow<Traffic?>(null)
    val now: StateFlow<Traffic?> = _now

    suspend fun sample() {
        val t = withContext(Dispatchers.IO) {
            runCatching { JSONObject(Ptcore.traffic()).let { Traffic(it.optLong("up"), it.optLong("down")) } }.getOrNull()
        }
        if (t != null) _now.value = t
    }

    fun clear() {
        _now.value = null
    }
}

/** 底层网络的种类（链路「本机」那一站的副文字）。 */
enum class NetKind(val label: String) { Wifi("Wi-Fi"), Cellular("移动数据"), Ethernet("以太网"), Other("网络") }

/** 本 App 跟踪的底层网络（NOT_VPN）现在是什么：由 VpnService 的网络回调写，没有网络或没在跑时为 null。 */
object UnderlyingNet {
    private val _kind = MutableStateFlow<NetKind?>(null)
    val kind: StateFlow<NetKind?> = _kind

    fun update(caps: NetworkCapabilities) {
        _kind.value = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetKind.Wifi
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetKind.Cellular
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetKind.Ethernet
            else -> NetKind.Other
        }
    }

    fun clear() {
        _kind.value = null
    }
}
