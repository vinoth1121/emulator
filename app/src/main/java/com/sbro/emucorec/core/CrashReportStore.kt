// SPDX-FileCopyrightText: 2026 EmuCore Team
// SPDX-License-Identifier: GPL-2.0-or-later

package com.sbro.emucorec.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.core.content.FileProvider
import com.sbro.emucorec.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

enum class UnexpectedExitKind {
    NativeFatal,
    AppCrash,
    LowMemory,
    NativeSignal,
    Anr,
    Unknown,
}

data class CrashReportSummary(
    val titleId: String,
    val gameTitle: String,
    val kind: UnexpectedExitKind,
    val detail: String,
    val timestampMs: Long,
    val reportFileName: String,
)

/**
 * Persists active gameplay session state and collects crash/exit evidence across process deaths
 * without interfering with ECC's guest memory signal handlers.
 */
object CrashReportStore {
    private const val REPORTS_DIR = "crash_reports"
    private const val ACTIVE_SESSION_FILE = "active_session.json"
    private const val LAST_JVM_CRASH_FILE = "last_crash.txt"
    private const val NATIVE_FATAL_FILE = "native_fatal.txt"
    private const val LAST_REPORT_META_FILE = "last_report.json"
    private const val LAST_REPORT_TEXT_FILE = "last_report.txt"
    private const val MAX_LOG_TAIL_BYTES = 8 * 1024
    private const val CLOCK_SKEW_GRACE_MS = 5_000L

    private val lock = Any()
    private val uncaughtInstalled = AtomicBoolean(false)

    @Volatile
    private var lastActiveTitleId: String = ""

    @Volatile
    private var lastActiveGameTitle: String = ""

    fun installUncaughtHandler(context: Context) {
        if (!uncaughtInstalled.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { writeJvmCrash(appContext, thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun markSessionStarted(context: Context, titleId: String, gameTitle: String) {
        val cleanId = titleId.trim()
        val cleanTitle = gameTitle.trim().ifBlank { cleanId }
        lastActiveTitleId = cleanId
        lastActiveGameTitle = cleanTitle
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val payload = JSONObject()
                .put("pid", Process.myPid())
                .put("titleId", cleanId)
                .put("gameTitle", cleanTitle)
                .put("startedAtMs", now)
                .put("updatedAtMs", now)
            writeAtomicText(File(reportsDir(context), ACTIVE_SESSION_FILE), payload.toString())
        }
    }

    fun updateSessionGame(context: Context, titleId: String, gameTitle: String) {
        val cleanId = titleId.trim()
        val cleanTitle = gameTitle.trim().ifBlank { cleanId }
        if (cleanId.isNotBlank()) lastActiveTitleId = cleanId
        if (cleanTitle.isNotBlank()) lastActiveGameTitle = cleanTitle
        synchronized(lock) {
            val file = File(reportsDir(context), ACTIVE_SESSION_FILE)
            val existing = runCatching {
                if (file.isFile) JSONObject(file.readText()) else null
            }.getOrNull() ?: return
            val now = System.currentTimeMillis()
            existing
                .put("pid", Process.myPid())
                .put("titleId", cleanId.ifBlank { existing.optString("titleId") })
                .put("gameTitle", cleanTitle.ifBlank { existing.optString("gameTitle") })
                .put("updatedAtMs", now)
            writeAtomicText(file, existing.toString())
        }
    }

    fun markSessionEndedCleanly(context: Context) {
        lastActiveTitleId = ""
        lastActiveGameTitle = ""
        synchronized(lock) {
            File(reportsDir(context), ACTIVE_SESSION_FILE).delete()
        }
    }

    fun consumeUnexpectedExitIfAny(context: Context): CrashReportSummary? {
        val appContext = context.applicationContext
        synchronized(lock) {
            val dir = reportsDir(appContext)
            val sessionFile = File(dir, ACTIVE_SESSION_FILE)
            if (!sessionFile.isFile) return loadPendingReportLocked(appContext)

            val session = runCatching { JSONObject(sessionFile.readText()) }.getOrNull()
            if (session == null) {
                sessionFile.delete()
                return loadPendingReportLocked(appContext)
            }

            val sessionPid = session.optInt("pid", -1)
            // Current process owns an active session; do not consume it.
            if (sessionPid == Process.myPid()) return loadPendingReportLocked(appContext)

            val titleId = session.optString("titleId").trim()
            val gameTitle = session.optString("gameTitle").trim().ifBlank { titleId }
            val startedAtMs = session.optLong("startedAtMs", 0L)
            val updatedAtMs = session.optLong("updatedAtMs", startedAtMs)

            val exitInfo = findHistoricalExitInfo(appContext, sessionPid)
            // Suppress only intentional user-initiated stops (e.g. swiping away from Recents).
            if (exitInfo != null && isUserStopped(exitInfo)) {
                sessionFile.delete()
                clearStaleNativeAndJvmFiles(appContext, dir, startedAtMs)
                return loadPendingReportLocked(appContext)
            }

            val ps3Root = runCatching { EmulatorStorage.ps3Root(appContext) }.getOrNull()
            val nativeFatalFile = ps3Root?.let { File(it, NATIVE_FATAL_FILE) }
            val nativeFatalText = nativeFatalFile
                ?.takeIf { it.isFile && it.length() > 0L && (startedAtMs <= 0L || it.lastModified() >= startedAtMs - CLOCK_SKEW_GRACE_MS) }
                ?.let { runCatching { it.readText().take(32 * 1024) }.getOrNull() }
                ?.takeIf(String::isNotBlank)

            val jvmCrashFile = File(dir, LAST_JVM_CRASH_FILE)
            val jvmCrashText = jvmCrashFile
                .takeIf { it.isFile && it.length() > 0L && (startedAtMs <= 0L || it.lastModified() >= startedAtMs - CLOCK_SKEW_GRACE_MS) }
                ?.let { runCatching { it.readText().take(32 * 1024) }.getOrNull() }
                ?.takeIf(String::isNotBlank)

            val (kind, detail) = classifyExit(exitInfo, nativeFatalText, jvmCrashText)
            val reportTimeMs = exitInfo?.timestamp?.takeIf { it > 0L } ?: updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            val reportText = buildFullReport(
                appContext = appContext,
                titleId = titleId,
                gameTitle = gameTitle,
                startedAtMs = startedAtMs,
                reportTimeMs = reportTimeMs,
                kind = kind,
                detail = detail,
                exitInfo = exitInfo,
                nativeFatalText = nativeFatalText,
                jvmCrashText = jvmCrashText,
                ps3Root = ps3Root,
            )

            writeAtomicText(File(dir, LAST_REPORT_TEXT_FILE), reportText)
            val summary = CrashReportSummary(
                titleId = titleId,
                gameTitle = gameTitle,
                kind = kind,
                detail = detail,
                timestampMs = reportTimeMs,
                reportFileName = LAST_REPORT_TEXT_FILE,
            )
            val meta = JSONObject()
                .put("titleId", summary.titleId)
                .put("gameTitle", summary.gameTitle)
                .put("kind", summary.kind.name)
                .put("detail", summary.detail)
                .put("timestampMs", summary.timestampMs)
                .put("reportFileName", summary.reportFileName)
            writeAtomicText(File(dir, LAST_REPORT_META_FILE), meta.toString())

            sessionFile.delete()
            if (nativeFatalText != null) nativeFatalFile?.delete()
            if (jvmCrashText != null) jvmCrashFile.delete()
            return summary
        }
    }

    fun loadPendingReport(context: Context): CrashReportSummary? = synchronized(lock) {
        loadPendingReportLocked(context.applicationContext)
    }

    fun dismissPendingReport(context: Context) {
        synchronized(lock) {
            val dir = reportsDir(context.applicationContext)
            File(dir, LAST_REPORT_META_FILE).delete()
            File(dir, LAST_REPORT_TEXT_FILE).delete()
        }
    }

    fun shareReportIntent(context: Context, summary: CrashReportSummary): Intent? {
        val dir = reportsDir(context.applicationContext)
        val reportFile = File(dir, File(summary.reportFileName).name)
        if (!reportFile.isFile) return null
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            reportFile,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "EmuCoreC Crash Report (${summary.titleId.ifBlank { "session" }})")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun loadPendingReportLocked(context: Context): CrashReportSummary? {
        val dir = reportsDir(context)
        val metaFile = File(dir, LAST_REPORT_META_FILE)
        val textFile = File(dir, LAST_REPORT_TEXT_FILE)
        if (!metaFile.isFile || !textFile.isFile) return null
        return runCatching {
            val json = JSONObject(metaFile.readText())
            CrashReportSummary(
                titleId = json.optString("titleId"),
                gameTitle = json.optString("gameTitle"),
                kind = UnexpectedExitKind.entries.firstOrNull { it.name == json.optString("kind") }
                    ?: UnexpectedExitKind.Unknown,
                detail = json.optString("detail"),
                timestampMs = json.optLong("timestampMs", 0L),
                reportFileName = LAST_REPORT_TEXT_FILE,
            )
        }.getOrNull()
    }

    private fun writeJvmCrash(context: Context, thread: Thread, throwable: Throwable) {
        val trace = StringWriter().use { sw ->
            PrintWriter(sw).use { pw -> throwable.printStackTrace(pw) }
            sw.toString()
        }
        val text = buildString {
            appendLine("Time: ${formatUtc(System.currentTimeMillis())}")
            appendLine("App: EmuCoreC ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Game: $lastActiveGameTitle ($lastActiveTitleId)")
            appendLine("Thread: ${thread.name} (${thread.id})")
            appendLine()
            appendLine(trace)
        }
        synchronized(lock) {
            writeAtomicText(File(reportsDir(context), LAST_JVM_CRASH_FILE), text)
        }
    }

    private fun findHistoricalExitInfo(context: Context, pid: Int): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || pid <= 0) return null
        return runCatching {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return null
            manager.getHistoricalProcessExitReasons(context.packageName, pid, 5)
                .firstOrNull { it.pid == pid }
        }.getOrNull()
    }

    private fun isUserStopped(info: ApplicationExitInfo): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return info.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.reason == ApplicationExitInfo.REASON_USER_STOPPED)
    }

    private fun clearStaleNativeAndJvmFiles(context: Context, dir: File, startedAtMs: Long) {
        val ps3Root = runCatching { EmulatorStorage.ps3Root(context) }.getOrNull()
        val nativeFatal = ps3Root?.let { File(it, NATIVE_FATAL_FILE) }
        if (nativeFatal?.isFile == true && (startedAtMs <= 0L || nativeFatal.lastModified() >= startedAtMs - CLOCK_SKEW_GRACE_MS)) {
            nativeFatal.delete()
        }
        val jvmCrash = File(dir, LAST_JVM_CRASH_FILE)
        if (jvmCrash.isFile && (startedAtMs <= 0L || jvmCrash.lastModified() >= startedAtMs - CLOCK_SKEW_GRACE_MS)) {
            jvmCrash.delete()
        }
    }

    private fun classifyExit(
        exitInfo: ApplicationExitInfo?,
        nativeFatalText: String?,
        jvmCrashText: String?,
    ): Pair<UnexpectedExitKind, String> {
        if (!nativeFatalText.isNullOrBlank()) {
            val firstLine = nativeFatalText.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(180)
            return UnexpectedExitKind.NativeFatal to firstLine
        }
        if (!jvmCrashText.isNullOrBlank()) {
            val exLine = jvmCrashText.lineSequence()
                .firstOrNull { it.contains("Exception") || it.contains("Error") }
                .orEmpty()
                .take(180)
            return UnexpectedExitKind.AppCrash to exLine
        }
        if (exitInfo != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val detail = exitInfo.description?.takeIf(String::isNotBlank)
                ?: "status=${exitInfo.status}, rss=${exitInfo.rss / 1024}MB, pss=${exitInfo.pss / 1024}MB"
            val kind = when (exitInfo.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> UnexpectedExitKind.LowMemory
                ApplicationExitInfo.REASON_CRASH_NATIVE -> UnexpectedExitKind.NativeSignal
                ApplicationExitInfo.REASON_CRASH -> UnexpectedExitKind.AppCrash
                ApplicationExitInfo.REASON_ANR -> UnexpectedExitKind.Anr
                ApplicationExitInfo.REASON_SIGNALED -> UnexpectedExitKind.NativeSignal
                else -> UnexpectedExitKind.Unknown
            }
            return kind to detail.take(180)
        }
        return UnexpectedExitKind.Unknown to ""
    }

    private fun buildFullReport(
        appContext: Context,
        titleId: String,
        gameTitle: String,
        startedAtMs: Long,
        reportTimeMs: Long,
        kind: UnexpectedExitKind,
        detail: String,
        exitInfo: ApplicationExitInfo?,
        nativeFatalText: String?,
        jvmCrashText: String?,
        ps3Root: File?,
    ): String = buildString {
        appendLine("EmuCoreC Unexpected Exit Report")
        appendLine("================================")
        appendLine("Generated: ${formatUtc(System.currentTimeMillis())}")
        appendLine("Exit time: ${formatUtc(reportTimeMs)}")
        if (startedAtMs > 0L && reportTimeMs >= startedAtMs) {
            appendLine("Session duration: ${(reportTimeMs - startedAtMs) / 1000L}s")
        }
        appendLine("App: EmuCoreC ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${if (BuildConfig.DEBUG) "debug" else "release"})")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("SoC: ${runCatching { MobileSocNameMapper.currentDeviceName() }.getOrDefault("unknown")}")
        appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
        runCatching {
            val am = appContext.getSystemService(ActivityManager::class.java)
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            if (mem.totalMem > 0L) {
                appendLine("RAM: ${mem.totalMem / (1024L * 1024L)} MB total, ${mem.availMem / (1024L * 1024L)} MB available now")
            }
        }
        appendLine("Game: ${gameTitle.ifBlank { "unknown" }} (${titleId.ifBlank { "unknown" }})")
        appendLine("Exit kind: ${kind.name}")
        if (detail.isNotBlank()) appendLine("Summary: $detail")

        if (exitInfo != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            appendLine()
            appendLine("--- Android Process Exit Info ---")
            appendLine("Reason code: ${exitInfo.reason} (${exitReasonName(exitInfo.reason)})")
            appendLine("Status / Signal: ${exitInfo.status}")
            appendLine("PSS: ${exitInfo.pss / 1024} MB, RSS: ${exitInfo.rss / 1024} MB")
            exitInfo.description?.takeIf(String::isNotBlank)?.let { appendLine("Description: $it") }
        }

        if (!nativeFatalText.isNullOrBlank()) {
            appendLine()
            appendLine("--- Native Fatal Error ---")
            appendLine(nativeFatalText.trim())
        }

        if (!jvmCrashText.isNullOrBlank()) {
            appendLine()
            appendLine("--- Uncaught App Exception ---")
            appendLine(jvmCrashText.trim())
        }

        if (ps3Root != null) {
            val logDirs = listOf(
                File(ps3Root, "cache"),
                ps3Root,
                File(ps3Root, "logs"),
            )
            val candidate = logDirs
                .flatMap { dir -> listOf(File(dir, "emucorec.log"), File(dir, "emucorec.old.log")) }
                .filter { it.isFile && it.length() > 0L }
                .maxByOrNull { it.lastModified() }
            if (candidate != null) {
                appendLine()
                appendLine("--- Tail of ${candidate.name} ---")
                appendLine(readTail(candidate, MAX_LOG_TAIL_BYTES))
            }
        }
    }

    private fun exitReasonName(reason: Int): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        when (reason) {
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            else -> "UNKNOWN($reason)"
        }
    } else {
        "UNAVAILABLE"
    }

    private fun readTail(file: File, maxBytes: Int): String = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val start = (len - maxBytes).coerceAtLeast(0L)
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            String(buf, Charsets.UTF_8)
        }
    }.getOrDefault("")

    private fun reportsDir(context: Context): File =
        File(context.filesDir, REPORTS_DIR).apply { mkdirs() }

    private fun writeAtomicText(target: File, content: String) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(content, Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            temp.delete()
        }
    }

    private fun formatUtc(timeMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(timeMs))
    }
}
