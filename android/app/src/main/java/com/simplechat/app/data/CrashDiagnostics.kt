package com.simplechat.app.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.simplechat.app.BuildConfig
import java.io.File
import java.util.Date

/** Local-only crash metadata. No prompts, response bodies, URLs, exception messages or API keys. */
object CrashDiagnostics {
    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val text = runCatching { buildReport(context, thread, error) }.getOrNull()
            runCatching { File(context.filesDir, "last-crash.txt").writeText(text ?: "") }
            runCatching { writePublicDownloads(context, text ?: "") }
            if (previous != null) previous.uncaughtException(thread, error)
            else { android.os.Process.killProcess(android.os.Process.myPid()); kotlin.system.exitProcess(10) }
        }
    }

    private fun buildReport(context: Context, thread: Thread, error: Throwable): String {
        val out = StringBuilder()
        out.appendLine("SimpleChat ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        out.appendLine("${Date()} Android ${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL}")
        out.appendLine("thread=${thread.name}")
        // 内存快照对定位 OOM 类闪退有用
        runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val mem = android.app.ActivityManager.MemoryInfo()
            am?.let {
                it.getMemoryInfo(mem)
                out.appendLine("mem avail=${mem.availMem} total=${mem.totalMem} low=${mem.lowMemory} threshold=${mem.threshold}")
            }
        }
        // 完整 Caused by 链路：沿 cause 链逐层展开，不截断
        var cause: Throwable? = error
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        while (cause != null && seen.add(cause)) {
            out.appendLine(cause.javaClass.name)
            cause.stackTrace.take(80).forEach { out.appendLine("  at $it") }
            cause = cause.cause
        }
        return out.toString()
    }

    /**
     * 崩溃日志强制落盘到公共下载目录（手机文件管理器 / 电脑连接都能直接看到 mychat_crash.txt）。
     * API 29+ 用 MediaStore（免存储权限）；旧版本直接写 File（有权限时才成功，失败时
     * filesDir 那份仍在）。
     */
    private fun writePublicDownloads(context: Context, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "mychat_crash.txt")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Files.getContentUri("external"), values,
            ) ?: return
            context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dir.isDirectory) File(dir, "mychat_crash.txt").writeText(text)
        }
    }

    fun file(context: Context): File? = File(context.filesDir, "last-crash.txt").takeIf { it.isFile }

    fun text(context: Context): String? = file(context)?.readText()

    fun clear(context: Context) {
        file(context)?.delete()
    }
}
