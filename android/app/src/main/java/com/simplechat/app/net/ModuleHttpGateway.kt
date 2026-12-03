package com.simplechat.app.net

// [FLESH]

import com.simplechat.app.BuildConfig
import com.simplechat.app.log.UsageLog
import mychat.framework.port.HttpGateway
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * [HttpGateway] 的 App 层实现：模块放行的网络请求走这里，用应用共享的 OkHttpClient
 * 发真实请求，结果转成纯文本返回（模块拿不到流/对象，只拿到字符串）。
 *
 * 域名白名单不在这里 —— framework 的 GatedHostBridge 已先过一道，这里只跑放行的。
 */
class ModuleHttpGateway(
    private val client: OkHttpClient
) : HttpGateway {

    override fun callApi(moduleId: String, url: String, method: String, headers: Map<String, String>, body: String?): String {
        val builder = Request.Builder().url(url).method(method, null)
        for ((k, v) in headers) builder.header(k, v)
        val bodyText = body
        if (bodyText != null && method != "GET") {
            builder.post(bodyText.toRequestBody(JSON))
        }
        val started = System.currentTimeMillis()
        val request = builder.build()
        return try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                if (BuildConfig.DEBUG) {
                    UsageLog.record(
                        "[API] 模块 $moduleId 请求 $url 成功，耗时 ${System.currentTimeMillis() - started} ms"
                    )
                }
                text
            }
        } catch (e: IOException) {
            if (BuildConfig.DEBUG) {
                UsageLog.record("[API] 模块 $moduleId 请求 $url 失败：${e.message}")
            }
            throw e
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
    }
}
