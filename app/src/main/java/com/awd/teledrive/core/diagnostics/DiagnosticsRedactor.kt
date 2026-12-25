package com.awd.teledrive.core.diagnostics

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Privacy redactor enforcing the non-negotiable allowlist & scrubbing contract (Section 9).
 *
 * Guarantees:
 * - Never records passwords, OTPs, API ID/hash, Telegram session/tokens, vault keys, phone numbers,
 *   usernames, chat titles, message/caption content, search queries, or exact file paths.
 * - Scrubs raw JVM stack traces and ApplicationExitInfo exit traces before storage and export
 *   while preserving frame class/method/line numbers and numeric error codes.
 * - Optional Hashed filename mode uses a per-install HMAC-SHA256 key stored outside the
 *   diagnostics directory and NEVER exported; outputs only the first 10 hex characters.
 */
object DiagnosticsRedactor {
    private const val HMAC_PREFS = "teledrive_diag_hmac"
    private const val HMAC_KEY_PREF = "install_hmac_key_hex"

    @Volatile
    private var cachedHmacKey: ByteArray? = null

    private val sensitiveFieldPattern = Regex(
        """\b(name|file|filename|caption|title|chatTitle|chat_title|phone|phoneNumber|phone_number|user|username|path|filePath|localPath|query|search|password|pass|otp|code_input|token|secret|apiHash|api_hash|apiId|api_id|authorization|bearer|cookie|session|vaultKey|recovery|recoveryCode)=("[^"]*"|'[^']*'|[^,\s;]+)""",
        RegexOption.IGNORE_CASE
    )
    private val quotedDoublePattern = Regex(""""[^"\r\n]{1,200}"""")
    private val quotedSinglePattern = Regex("""'[^'\r\n]{1,160}'""")
    private val uriPattern = Regex("""\b(content|file)://[^\s,;)\]]+""", RegexOption.IGNORE_CASE)
    private val unixPathPattern = Regex("""(?<![A-Za-z0-9._])(/[A-Za-z0-9._\-%+@~]+){2,}""")
    private val winPathPattern = Regex("""\b[A-Za-z]:\\[^\s,;)\]]+""")
    private val emailPattern = Regex("""\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}\b""")
    private val handlePattern = Regex("""(?<!\w)@[A-Za-z][A-Za-z0-9_]{3,31}\b""")
    private val phonePattern = Regex("""(?<!\w)\+?\d[\d\s\-()]{6,18}\d(?!\w)""")
    private val botTokenPattern = Regex("""\b\d{6,12}:[A-Za-z0-9_\-]{20,}\b""")
    private val jwtPattern = Regex("""\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\b""")
    private val bearerPattern = Regex("""\bBearer\s+[A-Za-z0-9._\-+/=]{12,}\b""", RegexOption.IGNORE_CASE)
    private val longHexSecretPattern = Regex("""(?<![A-Za-z0-9_])[a-fA-F0-9]{32,}\b""")
    private val mediaFileTokenPattern = Regex(
        """(?<![A-Za-z0-9._/:])[A-Za-z0-9_\-][A-Za-z0-9_\-. ]{0,80}\.(jpg|jpeg|png|webp|gif|heic|mp4|mkv|mov|avi|webm|mp3|m4a|wav|flac|ogg|pdf|doc|docx|xls|xlsx|ppt|pptx|zip|rar|7z|apk|txt|csv|json|bin|enc|eprev|db|jks)\b""",
        RegexOption.IGNORE_CASE
    )
    private val stackFrameLinePattern = Regex("""^\s*at\s+[A-Za-z0-9_.$<>]+\([^)]*\)\s*$""")
    private val exceptionHeaderPattern = Regex("""^(\s*(?:Caused by:\s*)?[A-Za-z0-9_.$]+(?:\$[A-Za-z0-9_]+)?)\s*:\s*(.*)$""")
    private val multiSpacePattern = Regex("""\s+""")

    /**
     * Allowlisted structural screen names (never route arguments or file paths).
     */
    fun normalizeScreenRoute(route: String?): String {
        val base = route.orEmpty().substringBefore('/').substringBefore('?').trim().lowercase()
        return when (base) {
            "home" -> "Home"
            "gallery" -> "Gallery"
            "gallery_backup_settings" -> "GalleryBackupSettings"
            "gallery_trash" -> "GalleryTrash"
            "gallery_stopped" -> "GalleryStopped"
            "gallery_viewer" -> "GalleryViewer"
            "starred" -> "Starred"
            "transfers" -> "Transfers"
            "settings", "settings_gallery" -> "Settings"
            "profile" -> "Profile"
            "about" -> "About"
            "cache_details" -> "CacheDetails"
            "cloud_analysis" -> "CloudAnalysis"
            "feedback" -> "Feedback"
            "secure_storage" -> "SecureStorage"
            "vault" -> "Vault"
            "preview" -> "Preview"
            "video_player" -> "VideoPlayer"
            "pdf_viewer" -> "PdfViewer"
            "text_viewer" -> "TextViewer"
            "login" -> "Login"
            "security" -> "Security"
            "" -> "Unknown"
            else -> "Other"
        }
    }

    /**
     * Anonymizes any internal slot string to a stable privacy-safe label (`slot_1`, `slot_2`, ...).
     * Never exposes raw phone numbers, Telegram user IDs, or arbitrary slot identifiers.
     */
    fun anonymizeSlot(rawSlot: String?, slotMap: MutableMap<String, String>): String {
        val clean = rawSlot.orEmpty().trim().ifBlank { "default" }
        when (clean.lowercase()) {
            "coroutine" -> return "sys_coroutine"
            "native_load" -> return "sys_native"
            "system", "app" -> return "sys_app"
        }
        val key = if (clean == "default") "default" else "k_${sha256Hex(clean).take(16)}"
        slotMap[key]?.let { return it }
        val assigned = if (clean == "default" && "slot_1" !in slotMap.values) {
            "slot_1"
        } else {
            var nextNum = 1
            while ("slot_$nextNum" in slotMap.values) nextNum++
            "slot_$nextNum"
        }
        slotMap[key] = assigned
        return assigned
    }

    /**
     * Scrubs a single-line breadcrumb or message field.
     */
    fun sanitizeLine(raw: String, maxLength: Int = 240): String {
        if (raw.isBlank()) return ""
        val cleaned = scrubText(
            raw.replace('\n', ' ').replace('\r', ' ')
        ).replace(multiSpacePattern, " ").trim()
        return cleaned.take(maxLength)
    }

    /**
     * Scrubs free-form text while keeping structural key=value pairs and error codes intact.
     */
    fun scrubText(input: String): String {
        var s = input
        s = s.replace(sensitiveFieldPattern) { m -> "${m.groupValues[1]}=<redacted>" }
        s = s.replace(jwtPattern, "<token>")
        s = s.replace(botTokenPattern, "<token>")
        s = s.replace(bearerPattern, "Bearer <token>")
        s = s.replace(uriPattern, "<uri>")
        s = s.replace(winPathPattern, "<path>")
        s = s.replace(unixPathPattern, "<path>")
        s = s.replace(quotedDoublePattern, "\"<redacted>\"")
        s = s.replace(quotedSinglePattern, "'<redacted>'")
        s = s.replace(emailPattern, "<email>")
        s = s.replace(handlePattern, "<handle>")
        s = s.replace(mediaFileTokenPattern, "<file>")
        s = s.replace(longHexSecretPattern, "<secret>")
        s = s.replace(phonePattern) { m ->
            // Preserve pure timestamps (13 digits starting with 17/18/19) or exact small numbers only when not phone-like
            val v = m.value.trim()
            if (v.length == 13 && v.all { it.isDigit() } && (v.startsWith("17") || v.startsWith("18") || v.startsWith("19"))) {
                v
            } else {
                "<phone>"
            }
        }
        return s
    }

    /**
     * Sanitizes a JVM/Kotlin stack trace before disk storage or export:
     * - Preserves `at pkg.Class.method(File.kt:123)` frames (source file names are code symbols, not user files).
     * - Preserves exception class names and numeric error codes.
     * - Redacts exception messages, paths, quoted filenames, phone numbers, and tokens.
     */
    fun sanitizeStackTrace(rawTrace: String, maxChars: Int = 48_000): String {
        if (rawTrace.isBlank()) return ""
        val lines = rawTrace.lines()
        val sb = StringBuilder(minOf(rawTrace.length, maxChars))
        for (line in lines) {
            val sanitizedLine = when {
                stackFrameLinePattern.matches(line) -> line
                line.trimStart().startsWith("... ") && line.trimEnd().endsWith(" more") -> line
                else -> {
                    val m = exceptionHeaderPattern.matchEntire(line)
                    if (m != null) {
                        val prefix = m.groupValues[1]
                        val msg = scrubText(m.groupValues[2]).take(300)
                        "$prefix: $msg"
                    } else {
                        scrubText(line).take(320)
                    }
                }
            }
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(sanitizedLine)
            if (sb.length >= maxChars) break
        }
        val out = sb.toString()
        return if (out.length > maxChars) {
            val half = (maxChars - 16) / 2
            out.take(half) + "\n…[clipped]…\n" + out.takeLast(half)
        } else {
            out
        }
    }

    /**
     * Sanitizes an ApplicationExitInfo trace head (ANR/native/crash trace) while preserving
     * thread headers, lock info, and Java/native stack frames.
     */
    fun sanitizeExitTrace(rawTrace: String, maxBytes: Int = 8_192): String {
        if (rawTrace.isBlank()) return ""
        val sanitized = rawTrace.lines().joinToString("\n") { line ->
            when {
                stackFrameLinePattern.matches(line) -> line
                line.trimStart().startsWith("#") && line.contains(" pc ") -> {
                    // Native tombstone frame: scrub any /data/user paths while preserving pc/lib/symbol
                    line.replace(Regex("""/data/user/\d+/"""), "<app_dir>/")
                        .replace(Regex("""/storage/emulated/\d+/[^\s]+"""), "<path>")
                }
                else -> scrubText(line)
            }
        }
        val bytes = sanitized.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= maxBytes) sanitized else String(bytes, 0, maxBytes, Charsets.UTF_8)
    }

    /**
     * Computes a deterministic 12-hex-char crash fingerprint from exception class + top 3 app frames.
     */
    fun computeCrashFingerprint(throwable: Throwable?): String {
        if (throwable == null) return "000000000000"
        val topFrames = throwable.stackTrace
            .filter { it.className.startsWith("com.awd.teledrive") }
            .ifEmpty { throwable.stackTrace.take(3) }
            .take(3)
            .joinToString("|") { "${it.className}.${it.methodName}:${it.lineNumber}" }
        val basis = "${throwable.javaClass.name}|$topFrames"
        return sha256Hex(basis).take(12)
    }

    fun computeCrashFingerprintFromTrace(sanitizedTrace: String): String {
        val lines = sanitizedTrace.lines().filter { it.isNotBlank() }
        val head = lines.firstOrNull()?.substringBefore(':')?.trim().orEmpty()
        val frames = lines.filter { it.trimStart().startsWith("at ") }.take(3).joinToString("|") { it.trim() }
        return sha256Hex("$head|$frames").take(12)
    }

    /**
     * Initializes or loads the per-install HMAC key stored outside `crash_log/`.
     * Key is never written into diagnostics files or exports.
     */
    fun ensureHmacKey(context: Context): ByteArray {
        cachedHmacKey?.let { return it }
        synchronized(this) {
            cachedHmacKey?.let { return it }
            val prefs = context.applicationContext.getSharedPreferences(HMAC_PREFS, Context.MODE_PRIVATE)
            val existingHex = prefs.getString(HMAC_KEY_PREF, null)
            val keyBytes = if (!existingHex.isNullOrBlank() && existingHex.length == 64) {
                hexToBytes(existingHex)
            } else {
                ByteArray(32).also { SecureRandom().nextBytes(it) }.also { fresh ->
                    prefs.edit().putString(HMAC_KEY_PREF, bytesToHex(fresh)).apply()
                }
            }
            cachedHmacKey = keyBytes
            return keyBytes
        }
    }

    /**
     * Computes a per-install HMAC-SHA256 filename token (10 hex chars).
     * Never reversible without the device-local key, and key is never exported.
     */
    fun hashFilename(fileName: String, keyBytes: ByteArray? = cachedHmacKey): String {
        val clean = fileName.trim()
        if (clean.isEmpty()) return "fn_empty"
        val key = keyBytes ?: return "fn_nokey"
        return runCatching {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            val digest = mac.doFinal(clean.toByteArray(Charsets.UTF_8))
            "fn_" + bytesToHex(digest).take(10)
        }.getOrDefault("fn_err")
    }

    private fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return bytesToHex(md.digest(input.toByteArray(Charsets.UTF_8)))
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hex = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
