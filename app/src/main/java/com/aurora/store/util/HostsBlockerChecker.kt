/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.util

import android.content.Context
import android.util.Log
import com.aurora.store.data.installer.AppInstaller
import com.topjohnwu.superuser.Shell
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

data class WatchedHostDomain(
    val host: String,
    val description: String,
    val required: Boolean = true
)

data class BlockedHostEntry(
    val lineNumber: Int,
    val ip: String,
    val host: String,
    val rawLine: String,
    val description: String,
    val required: Boolean
)

data class HostsCheckResult(
    val hostsFilePath: String?,
    val isSystemlessHosts: Boolean,
    val readable: Boolean,
    val errorMessage: String? = null,
    val blockedEntries: List<BlockedHostEntry> = emptyList(),
    val hasRoot: Boolean = false,
    val checkedDomainsCount: Int = 0,
    val fingerprint: String = ""
) {
    val hasRequiredBlocks: Boolean
        get() = blockedEntries.any { it.required }
}

data class HostsFixResult(
    val success: Boolean,
    val message: String,
    val backupPath: String? = null,
    val updatedCheck: HostsCheckResult? = null
)

object HostsBlockerChecker {
    private const val TAG = "HostsBlockerChecker"
    private const val UNBLOCKED_PREFIX = "# [AuroraStore unblocked] "
    private const val BACKUP_PATH = "/data/local/tmp/hosts.aurora.bak"
    private const val SYSTEMLESS_HOSTS_PATH = "/data/adb/modules/hosts/system/etc/hosts"

    private val SINKHOLE_IPS = setOf(
        "0.0.0.0",
        "127.0.0.1",
        "127.0.1.1",
        "::",
        "::1",
        "0:0:0:0:0:0:0:0",
        "0:0:0:0:0:0:0:1"
    )

    private val CORE_WATCHED_DOMAINS = listOf(
        // GitHub & updates / whitelist / patched apps
        WatchedHostDomain("github.com", "גיטהאב — הורדת עדכונים ואפליקציות מותאמות", required = true),
        WatchedHostDomain("api.github.com", "GitHub API — בדיקת עדכונים לאורורה", required = true),
        WatchedHostDomain("raw.githubusercontent.com", "GitHub Raw — רשימה לבנה ומקורות אפליקציות", required = true),
        WatchedHostDomain("objects.githubusercontent.com", "GitHub Objects — הורדת קבצי APK", required = true),
        WatchedHostDomain("release-assets.githubusercontent.com", "GitHub Release Assets — הורדת גרסאות שחרור", required = true),
        WatchedHostDomain("codeload.github.com", "GitHub Codeload — משאבים מגיטהאב", required = true),

        // Aurora services & whitelist requests
        WatchedHostDomain("aurora-whitelist-chi.vercel.app", "שליחת בקשות להוספת אפליקציות לחנות", required = true),
        WatchedHostDomain("auroraoss.com", "שרת התחברות אנונימית ל-Aurora (Dispenser)", required = true),

        // Google Play & icons
        WatchedHostDomain("android.clients.google.com", "חנות Google Play (API ואימות)", required = true),
        WatchedHostDomain("play.google.com", "Google Play Web וחיפוש אפליקציות", required = true),
        WatchedHostDomain("www.googleapis.com", "שירותי אימות Google API", required = true),
        WatchedHostDomain("accounts.google.com", "התחברות לחשבון Google", required = true),
        WatchedHostDomain("play-lh.googleusercontent.com", "טעינת אייקונים וצילומי מסך", required = true),
        WatchedHostDomain("play-apps-features.googleusercontent.com", "טעינת תמונות קטגוריות", required = true),

        // Optional metadata
        WatchedHostDomain("reports.exodus-privacy.eu.org", "דוחות פרטיות (Exodus)", required = false),
        WatchedHostDomain("plexus.techlore.tech", "בדיקת תאימות (Plexus)", required = false)
    )

    fun buildWatchedDomains(context: Context): List<WatchedHostDomain> {
        val map = LinkedHashMap<String, WatchedHostDomain>()
        CORE_WATCHED_DOMAINS.forEach { domain ->
            map[domain.host.lowercase(Locale.ROOT)] = domain
        }

        val dispensers = Preferences.getStringSet(context, Preferences.PREFERENCE_DISPENSER_URLS)
        dispensers.forEach { url ->
            extractHost(url)?.let { host ->
                val normalized = host.lowercase(Locale.ROOT)
                if (normalized !in map) {
                    map[normalized] = WatchedHostDomain(
                        host = normalized,
                        description = "שרת Dispenser מותאם אישית",
                        required = true
                    )
                }
            }
        }

        return map.values.toList()
    }

    private fun extractHost(url: String): String? = try {
        val uri = URI(url.trim())
        uri.host?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun findHostsPath(canCheckRoot: Boolean): Pair<String, Boolean> {
        val systemless = File(SYSTEMLESS_HOSTS_PATH)
        val systemlessExists = systemless.exists() || (
            canCheckRoot && Shell.cmd("test -f $SYSTEMLESS_HOSTS_PATH && echo YES")
                .exec().out.any { it.trim() == "YES" }
        )
        if (systemlessExists) {
            return SYSTEMLESS_HOSTS_PATH to true
        }
        val sysHosts = File("/system/etc/hosts")
        if (sysHosts.exists() || sysHosts.canRead()) {
            return sysHosts.absolutePath to false
        }
        val etcHosts = File("/etc/hosts")
        if (etcHosts.exists() || etcHosts.canRead()) {
            return etcHosts.absolutePath to false
        }
        return "/system/etc/hosts" to false
    }

    private fun readHostsLines(path: String, checkRoot: Boolean): Pair<List<String>?, String?> {
        try {
            val file = File(path)
            if (file.exists() && file.canRead()) {
                return file.readLines(Charsets.UTF_8) to null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Direct read failed for $path: ${e.message}")
        }

        if (checkRoot) {
            return try {
                val res = Shell.cmd("cat \"$path\"").exec()
                if (res.isSuccess) {
                    res.out to null
                } else {
                    null to (res.err.joinToString("\n").ifBlank { "לא ניתן לקרוא את קובץ ה-hosts" })
                }
            } catch (e: Exception) {
                null to (e.message ?: "שגיאה בקריאת קובץ hosts דרך Root")
            }
        }

        return null to "לא ניתן לקרוא את קובץ ה-hosts"
    }

    fun checkHosts(context: Context, forceCheckRoot: Boolean = false): HostsCheckResult {
        val watched = buildWatchedDomains(context)
        val watchedMap = watched.associateBy { it.host.lowercase(Locale.ROOT) }

        val systemlessReadable = File(SYSTEMLESS_HOSTS_PATH).let {
            it.exists() && it.canRead()
        }
        val initialPath = when {
            systemlessReadable -> SYSTEMLESS_HOSTS_PATH
            File("/system/etc/hosts").exists() -> "/system/etc/hosts"
            File("/etc/hosts").exists() -> "/etc/hosts"
            else -> "/system/etc/hosts"
        }

        var (lines, err) = readHostsLines(initialPath, checkRoot = false)
        var resolvedPath = initialPath
        var isSystemless = systemlessReadable
        var hasRoot = false

        if (lines == null || forceCheckRoot) {
            hasRoot = try {
                AppInstaller.hasRootAccess()
            } catch (_: Exception) {
                false
            }
            if (hasRoot) {
                val (rootPath, rootSystemless) = findHostsPath(canCheckRoot = true)
                resolvedPath = rootPath
                isSystemless = rootSystemless
                val rootRead = readHostsLines(resolvedPath, checkRoot = true)
                lines = rootRead.first
                err = rootRead.second
            }
        }

        if (lines == null) {
            return HostsCheckResult(
                hostsFilePath = resolvedPath,
                isSystemlessHosts = isSystemless,
                readable = false,
                errorMessage = err ?: "קובץ ה-hosts אינו זמין לקריאה",
                hasRoot = hasRoot,
                checkedDomainsCount = watched.size
            )
        }

        val blocked = mutableListOf<BlockedHostEntry>()
        lines.forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed

            val withoutComment = trimmed.substringBefore('#').trim()
            if (withoutComment.isEmpty()) return@forEachIndexed

            val tokens = withoutComment.split(Regex("\\s+"))
            if (tokens.size < 2) return@forEachIndexed

            val ip = tokens[0].lowercase(Locale.ROOT)
            if (ip !in SINKHOLE_IPS) return@forEachIndexed

            for (i in 1 until tokens.size) {
                val entryHost = tokens[i].lowercase(Locale.ROOT)
                val matched = matchWatchedDomains(entryHost, watchedMap)
                matched.forEach { domain ->
                    blocked.add(
                        BlockedHostEntry(
                            lineNumber = idx + 1,
                            ip = ip,
                            host = domain.host,
                            rawLine = rawLine,
                            description = domain.description,
                            required = domain.required
                        )
                    )
                }
            }
        }

        val uniqueBlocked = blocked.distinctBy { "${it.ip}:${it.host}" }

        if (!hasRoot && uniqueBlocked.isNotEmpty()) {
            hasRoot = try {
                AppInstaller.hasRootAccess()
            } catch (_: Exception) {
                false
            }
            if (hasRoot) {
                val (rootPath, rootSystemless) = findHostsPath(canCheckRoot = true)
                resolvedPath = rootPath
                isSystemless = rootSystemless
            }
        }

        val fingerprint = computeFingerprint(uniqueBlocked)

        return HostsCheckResult(
            hostsFilePath = resolvedPath,
            isSystemlessHosts = isSystemless,
            readable = true,
            blockedEntries = uniqueBlocked,
            hasRoot = hasRoot,
            checkedDomainsCount = watched.size,
            fingerprint = fingerprint
        )
    }

    private fun matchWatchedDomains(
        hostsEntry: String,
        watchedMap: Map<String, WatchedHostDomain>
    ): List<WatchedHostDomain> {
        watchedMap[hostsEntry]?.let { return listOf(it) }

        if (hostsEntry.startsWith("*.")) {
            val suffix = hostsEntry.removePrefix("*.").lowercase(Locale.ROOT)
            return watchedMap.values.filter { watched ->
                val h = watched.host.lowercase(Locale.ROOT)
                h == suffix || h.endsWith(".$suffix")
            }
        }
        return emptyList()
    }

    private fun computeFingerprint(entries: List<BlockedHostEntry>): String {
        if (entries.isEmpty()) return ""
        val key = entries
            .map { "${it.ip}:${it.host.lowercase(Locale.ROOT)}" }
            .sorted()
            .joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    fun unblockHosts(context: Context): HostsFixResult {
        val hasRoot = try {
            AppInstaller.hasRootAccess()
        } catch (_: Exception) {
            false
        }
        if (!hasRoot) {
            return HostsFixResult(
                success = false,
                message = "אין הרשאת Root במכשיר — לא ניתן לערוך את קובץ ה-hosts אוטומטית."
            )
        }

        val watchedMap = buildWatchedDomains(context).associateBy { it.host.lowercase(Locale.ROOT) }
        val (targetPath, isSystemless) = findHostsPath(canCheckRoot = true)
        val (lines, readErr) = readHostsLines(targetPath, checkRoot = true)
        if (lines == null) {
            return HostsFixResult(
                success = false,
                message = "כשל בקריאת קובץ hosts: ${readErr ?: "שגיאה לא ידועה"}"
            )
        }

        var changedCount = 0
        val newLines = mutableListOf<String>()

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                newLines.add(rawLine)
                continue
            }

            val codePart = rawLine.substringBefore('#')
            val commentPart = if (rawLine.contains('#')) "#" + rawLine.substringAfter('#') else ""
            val trimmedCode = codePart.trim()
            val tokens = trimmedCode.split(Regex("\\s+"))

            if (tokens.size < 2 || tokens[0].lowercase(Locale.ROOT) !in SINKHOLE_IPS) {
                newLines.add(rawLine)
                continue
            }

            val ipToken = tokens[0]
            val keptHosts = mutableListOf<String>()
            val removedHosts = mutableListOf<String>()

            for (i in 1 until tokens.size) {
                val tokenHost = tokens[i]
                val matched = matchWatchedDomains(tokenHost.lowercase(Locale.ROOT), watchedMap)
                if (matched.isNotEmpty()) {
                    removedHosts.add(tokenHost)
                } else {
                    keptHosts.add(tokenHost)
                }
            }

            if (removedHosts.isEmpty()) {
                newLines.add(rawLine)
            } else {
                changedCount += removedHosts.size
                if (keptHosts.isEmpty()) {
                    newLines.add("$UNBLOCKED_PREFIX$rawLine")
                } else {
                    val keptLine = buildString {
                        append(ipToken)
                        append(' ')
                        append(keptHosts.joinToString(" "))
                        if (commentPart.isNotEmpty()) {
                            append(' ')
                            append(commentPart)
                        }
                    }
                    newLines.add(keptLine)
                    newLines.add("$UNBLOCKED_PREFIX$ipToken ${removedHosts.joinToString(" ")}")
                }
            }
        }

        if (changedCount == 0) {
            val recheck = checkHosts(context, forceCheckRoot = true)
            return HostsFixResult(
                success = true,
                message = "לא נמצאו שורות חסימה רלוונטיות ל-Aurora להסרה.",
                updatedCheck = recheck
            )
        }

        val tempFile = File(context.cacheDir, "hosts_aurora_patched.tmp")
        return try {
            tempFile.writeText(newLines.joinToString("\n") + "\n", Charsets.UTF_8)

            val backupRes = Shell.cmd("cp \"$targetPath\" \"$BACKUP_PATH\"").exec()
            if (!backupRes.isSuccess) {
                Log.w(TAG, "Backup failed: ${backupRes.err.joinToString("\n")}")
            }

            val writeCmd = if (isSystemless) {
                "cp \"${tempFile.absolutePath}\" \"$targetPath\" && chmod 644 \"$targetPath\" && chown 0:0 \"$targetPath\" && (chcon u:object_r:system_file:s0 \"$targetPath\" 2>/dev/null || true)"
            } else {
                val mountPoint = if (targetPath.startsWith("/system/")) "/system" else "/"
                "(mount -o rw,remount $mountPoint 2>/dev/null || mount -o rw,remount / 2>/dev/null) && " +
                    "cp \"${tempFile.absolutePath}\" \"$targetPath\" && " +
                    "chmod 644 \"$targetPath\" && chown 0:0 \"$targetPath\" && " +
                    "(chcon u:object_r:system_file:s0 \"$targetPath\" 2>/dev/null || true) && " +
                    "(mount -o ro,remount $mountPoint 2>/dev/null || true)"
            }

            val writeRes = Shell.cmd(writeCmd).exec()
            if (!writeRes.isSuccess) {
                val errText = writeRes.err.joinToString("\n").ifBlank { "המחיצה לקריאה בלבד" }
                return HostsFixResult(
                    success = false,
                    message = "לא ניתן לכתוב לקובץ $targetPath ($errText). אם יש לך Magisk, הפעל את המודול Systemless Hosts ונסה שוב."
                )
            }

            val updated = checkHosts(context, forceCheckRoot = true)
            if (updated.blockedEntries.isEmpty()) {
                HostsFixResult(
                    success = true,
                    message = "הוסרו $changedCount חסימות בהצלחה! נשמר גיבוי ב-$BACKUP_PATH.",
                    backupPath = BACKUP_PATH,
                    updatedCheck = updated
                )
            } else {
                HostsFixResult(
                    success = false,
                    message = "הוסרו $changedCount שורות, אך עדיין נותרו ${updated.blockedEntries.size} חסימות פעילות.",
                    backupPath = BACKUP_PATH,
                    updatedCheck = updated
                )
            }
        } catch (e: Exception) {
            HostsFixResult(
                success = false,
                message = "שגיאה בעת עדכון קובץ hosts: ${e.message ?: "שגיאה לא ידועה"}"
            )
        } finally {
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (_: Exception) {
            }
        }
    }
}
