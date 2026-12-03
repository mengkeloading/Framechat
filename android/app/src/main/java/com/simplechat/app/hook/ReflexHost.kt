package com.simplechat.app.hook

// [FLESH]
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import mychat.framework.butler.ButlerManager
import mychat.framework.event.EventBus
import mychat.framework.event.ClipboardEvent
import mychat.framework.event.NetworkEvent
import mychat.framework.event.ReflexEvent
import mychat.framework.hook.AuditLog
import mychat.framework.hook.GatedHostBridge
import mychat.framework.hook.HookSession
import mychat.framework.hook.ModuleDispatcher
import mychat.framework.hook.ModuleSource
import mychat.framework.port.HostToastPort
import mychat.framework.port.HttpGateway

/**
 * 反射弧宿主：订阅过滤 → 管家判定 → 命中走钩子沙箱。
 *
 * 挂哪些系统监听由**全量模块的订阅列表**决定：没人订阅 onClipboardChange /
 * onNetworkStatusChange 就一个监听都不挂，系统零开销。模块表重扫后 start()
 * 幂等收敛到最新订阅。
 */
class ReflexHost(
    private val app: Application,
    private val source: ModuleSource,
    private val executors: mychat.framework.hook.ExecutorRegistry,
    private val httpGateway: HttpGateway,
    private val toast: HostToastPort,
    private val onDebug: (String) -> Unit,
    private val butlerRouterManager: mychat.framework.butler.ButlerRouterManager,
    private val butler: mychat.framework.butler.ButlerManager,
    private val mode: suspend () -> String?,
) {
    private val clipboardManager: ClipboardManager? =
        app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private val connectivityManager: ConnectivityManager =
        app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val eventBus = EventBus(
        router = butlerRouterManager,
        mode = mode,
        metas = source.all().map { butler.toMeta(it) },
        onDispatch = { event, moduleId -> scope.launch { dispatch(event, moduleId) } },
    )

    private var clipboardWanted = false
    private var networkWanted = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** 按当前全量模块订阅挂载 / 摘除监听；重复调用幂等。 */
    fun start() {
        val subscribed = subscribedTypes()
        val wantClipboard = "onClipboardChange" in subscribed
        val wantNetwork = "onNetworkStatusChange" in subscribed
        if (wantClipboard == clipboardWanted && wantNetwork == networkWanted) return
        if (!wantClipboard && clipboardWanted) {
            clipboardManager?.removePrimaryClipChangedListener(clipboardListener)
        }
        clipboardWanted = wantClipboard
        if (clipboardWanted) clipboardManager?.addPrimaryClipChangedListener(clipboardListener)
        if (!wantNetwork && networkWanted) {
            networkCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
            networkCallback = null
        }
        networkWanted = wantNetwork
        if (networkWanted) networkCallback = registerNetworkCallback()
        onDebug("reflex:clipboard=" + clipboardWanted + " network=" + networkWanted)
    }

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboardManager?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        if (clip.isBlank()) return@OnPrimaryClipChangedListener
        onDebug("reflex:clipboard len=" + clip.length)
        scope.launch { eventBus.publish(ClipboardEvent(text = clip)) }
    }

    private fun registerNetworkCallback(): ConnectivityManager.NetworkCallback {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = publishNetwork(true)
            override fun onLost(network: Network) = publishNetwork(false)
            override fun onCapabilitiesChanged(
                network: Network,
                caps: NetworkCapabilities,
            ) = publishNetwork(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        }
        runCatching { connectivityManager.registerDefaultNetworkCallback(cb) }
        return cb
    }

    private fun publishNetwork(online: Boolean) {
        onDebug("reflex:network=" + online)
        scope.launch {
            eventBus.publish(NetworkEvent(online = online))
        }
    }

    /** 命中模块后走钩子沙箱执行（事件式入口，模块不能返回改写文本）。 */
    private suspend fun dispatch(event: ReflexEvent, moduleId: String) {
        val session = HookSession(id = "reflex", activeHardModules = listOf(moduleId))
        val dispatcher = ModuleDispatcher(
            source = source,
            executors = executors,
            bridges = GatedHostBridge.factory(
                source = source,
                audit = AuditLog(),
                sessionData = { mychat.framework.hook.SessionData(session) },
                httpGateway = httpGateway,
                toast = toast,
                onSecurity = { },
            ),
            maxInvokeDepth = 3,
            onFormatCheck = { },
            onDebug = onDebug,
        )
        val envelope =
            """{"event":"${event.type}","text":"${event.payload.replace("\\", "\\\\").replace("\"", "\\\"")}"}"""
        val result = runCatching { dispatcher.dispatchInput(session, envelope) }
            .onFailure { onDebug("reflex:dispatch fail " + it.javaClass.simpleName) }
        val outcome = result.getOrNull()?.let { r ->
            when (r) {
                is mychat.framework.hook.HookAResult.Pass -> "pass"
                is mychat.framework.hook.HookAResult.Local -> "local"
                is mychat.framework.hook.HookAResult.Context -> "context"
            }
        } ?: "fail"
        onDebug("reflex:hit " + moduleId + " -> " + outcome)
    }

    private fun subscribedTypes(): Set<String> =
        source.all()
            .flatMap { runCatching { butler.toMeta(it).subscriptions }.getOrDefault(emptyList()) }
            .toSet()

    fun stop() {
        scope.cancel()
        clipboardManager?.removePrimaryClipChangedListener(clipboardListener)
        networkCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
    }
}
