package com.simplechat.app.hook

// [FLESH]

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import mychat.framework.hook.ExecutorOutcome
import mychat.framework.hook.HostBridge
import mychat.framework.hook.ModuleExecutor
import mychat.framework.hook.ModulePackage
import mychat.framework.json.JsonValue
import mychat.framework.json.parseJson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * HTML 模块引擎（engine: html）。
 *
 * 模块作者在 index.html 里定义全局函数：
 *   window.mychatRun = function (inputJson, host) { ... return "结果字符串" }
 * host 上只有 manifest.permissions 声明过的能力（无权限的方法调用即抛异常，
 * JS 侧表现为调用失败，配合 fail-open 语义）。
 *
 * 模块契约要求同步返回：WebView 的回调都在主线程，这里用 CountDownLatch
 * 把异步桥接回阻塞（调用方线程等，WebView 在主线程跑）。
 */
class WebViewModuleExecutor(
    private val context: Context
) : ModuleExecutor {

    override val engineId: String = ENGINE_HTML

    override fun run(
        module: ModulePackage,
        phase: String,
        envelope: String,
        host: HostBridge
    ): ExecutorOutcome {
        val latch = CountDownLatch(1)
        val result = arrayOf<String?>(null)
        val pageError = arrayOf<String?>(null)
        val webView = arrayOf<WebView?>(null)

        fun onMain() {
            val view = WebView(context)
            webView[0] = view
            view.settings.javaScriptEnabled = true
            view.webChromeClient = WebChromeClient()
            view.addJavascriptInterface(HostJsInterface(module, host), "__mychatHost")
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    view.evaluateJavascript(
                        "javascript:window.mychatRun ? String(window.mychatRun(${jsString(envelope)}, __mychatHost)) : null",
                        { value ->
                            result[0] = unquote(value)
                            latch.countDown()
                        }
                    )
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    pageError[0] = "page_error: ${error.description}"
                    latch.countDown()
                }
            }
            view.loadUrl("file:///android_asset/modules/${module.id}/index.html")
        }

        fun destroyOnMain() {
            webView[0]?.let { view ->
                view.stopLoading()
                view.removeJavascriptInterface("__mychatHost")
                view.destroy()
            }
            webView[0] = null
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            onMain()
        } else {
            Handler(Looper.getMainLooper()).post { onMain() }
        }
        latch.await(EXEC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        Handler(Looper.getMainLooper()).post { destroyOnMain() }
        val err = pageError[0]
        if (err != null) {
            return ExecutorOutcome.Skipped(err)
        }
        return ExecutorOutcome.Produced(result[0])
    }

    /** 足够用的 JS 字符串字面量转义。 */
    private fun jsString(text: String): String {
        val sb = StringBuilder(text.length + 2)
        sb.append('"')
        for (c in text) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** evaluateJavascript 回传的值是 JSON 字符串字面量，去掉外层引号与常见转义。 */
    private fun unquote(value: String): String {
        val t = value.trim()
        if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t")
        }
        return t
    }

    companion object {
        const val ENGINE_HTML = "html"
        private const val EXEC_TIMEOUT_MS = 5_000L
    }
}

/**
 * WebView 注入的 host 对象：按 manifest.permissions 放行。
 * 未声明的能力调用即抛异常（JS 侧表现为调用失败）。
 */
class HostJsInterface(
    private val module: ModulePackage,
    private val host: HostBridge
) {
    @JavascriptInterface
    fun requestLocalAction(action: String, payloadJson: String): String =
        host.requestLocalAction(action, payloadJson)

    @JavascriptInterface
    fun showToast(message: String) {
        check(module.manifest.permissions.contains("ui_toast")) {
            "permission_denied: ui_toast"
        }
        host.showToast(message)
    }

    @JavascriptInterface
    fun callApi(url: String, method: String, headers: String, body: String?): String {
        check(module.manifest.permissions.contains("network")) {
            "permission_denied: network"
        }
        val headerMap = (parseJson(headers) as? JsonValue.Obj)?.fields?.mapNotNull { (k, v) ->
            (v as? JsonValue.Str)?.value?.let { k to it }
        }?.toMap() ?: emptyMap()
        return host.callApi(url, method, headerMap, body)
    }
}
