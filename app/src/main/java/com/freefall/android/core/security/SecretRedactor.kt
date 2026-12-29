package com.freefall.android.core.security

import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Scrubs API keys, tokens, URL credentials, and typed user text from all outputs,
 * logs, task history, and error messages — faithful to Freefall v0.4.0 `redact.py` & `typed_text.py`.
 */
object SecretRedactor {
    const val MARK = "[redacted]"
    private const val MIN_SECRET_LEN = 8
    private const val CUT_LEN = 12
    private const val MAX_SCAN = 64 * 1024

    private val registeredSecrets = CopyOnWriteArraySet<String>()
    private val sessionPasswords = CopyOnWriteArraySet<String>()

    private val URL_CREDS_RE = Regex("""\b[a-zA-Z][a-zA-Z0-9+.-]*://[^\s/@]+@""")
    private val KEY_SHAPED_RE = Regex("""(?=.*[0-9])(?=.*[A-Za-z])[A-Za-z0-9._~+/=\-]{16,}""")

    private val PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=\-]{6,}""", RegexOption.IGNORE_CASE) to "$1 $MARK",
        Regex(
            """([?&;](?:key|api[_-]?key|apikey|access[_-]?token|token|secret|sig|signature|x-amz-signature|x-goog-signature)=)[^&\s"'<>]+""",
            RegexOption.IGNORE_CASE
        ) to "$1$MARK",
        Regex(
            """((?:x-goog-api-key|x-api-key|api[_-]?key|access[_-]?token|authorization)["']?\s*[:=]\s*["']?)(?!Bearer\b|Basic\b)[^\s"',;&}]{6,}""",
            RegexOption.IGNORE_CASE
        ) to "$1$MARK",
        Regex("""\bsk-[A-Za-z0-9_\-]{8,}""") to MARK,
        Regex("""\bxox[abposr]-[A-Za-z0-9\-]{8,}""") to MARK,
        Regex("""\bvck_[A-Za-z0-9_\-]{16,}""") to MARK,
        Regex("""\bAIza[0-9A-Za-z_\-]{30,}""") to MARK,
        Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}""") to MARK
    )

    private val TYPE_LINE_RE = Regex("""((?:^|[\n•*-]\s*)type(?:\s+#\d+)?\s+)("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*')""", RegexOption.IGNORE_CASE)

    fun registerSecret(secret: String?) {
        if (secret.isNullOrBlank()) return
        val trimmed = secret.trim()
        if (trimmed.length < MIN_SECRET_LEN) return
        registeredSecrets.add(secret)
        registeredSecrets.add(trimmed)
        runCatching { URLEncoder.encode(trimmed, "UTF-8") }.getOrNull()?.let {
            if (it.length >= MIN_SECRET_LEN) registeredSecrets.add(it)
        }
    }

    fun clearRegisteredSecrets() {
        registeredSecrets.clear()
    }

    fun rememberTypedPassword(value: String) {
        val trimmed = value.trim()
        if (trimmed.length >= 4) {
            sessionPasswords.add(trimmed)
        }
    }

    fun clearSessionPasswords() {
        sessionPasswords.clear()
    }

    /**
     * Freefall v0.4.0 rule: typing a saved API key or a password entered earlier
     * in the task into a non-password field must ALWAYS ask for confirmation.
     */
    fun containsSavedSecretOrPassword(text: String): Boolean {
        if (text.isEmpty()) return false
        for (secret in registeredSecrets) {
            if (secret.length >= MIN_SECRET_LEN && text.contains(secret)) return true
        }
        for (pwd in sessionPasswords) {
            if (pwd.length >= 4 && text.contains(pwd)) return true
        }
        return false
    }

    /**
     * Scrub all known secrets, truncated key prefixes/suffixes, and token shapes from text.
     */
    fun redact(raw: String, extraSecrets: Collection<String> = emptyList()): String {
        if (raw.isEmpty()) return raw
        var out = if (raw.length > MAX_SCAN) raw.substring(0, MAX_SCAN) else raw

        val allSecrets = (registeredSecrets + extraSecrets)
            .filter { it.length >= MIN_SECRET_LEN }
            .distinct()
            .sortedByDescending { it.length }

        for (secret in allSecrets) {
            if (out.contains(secret)) {
                out = out.replace(secret, MARK)
            }
            // Scrub truncated key prefixes/suffixes if the error body truncated a key
            if (secret.length >= CUT_LEN && KEY_SHAPED_RE.containsMatchIn(secret)) {
                val prefix = secret.take(CUT_LEN)
                if (out.contains(prefix)) {
                    out = out.replace(Regex("${Regex.escape(prefix)}[A-Za-z0-9._~+/=\\-]*"), MARK)
                }
            }
        }

        // Scrub URL credentials (user:pass@host)
        out = URL_CREDS_RE.replace(out) { m ->
            val token = m.value
            val schemeEnd = token.indexOf("://")
            if (schemeEnd >= 0) token.substring(0, schemeEnd + 3) + MARK + "@" else token
        }

        for ((pattern, replacement) in PATTERNS) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    /**
     * Scrub typed text before saving to history or exporting Copy Log:
     * keeps only character count and kind (`[typed 12 chars: password]`).
     */
    fun scrubTypedCommand(commandLine: String, isPassword: Boolean = false): String {
        val redacted = redact(commandLine)
        return TYPE_LINE_RE.replace(redacted) { m ->
            val prefix = m.groupValues[1]
            val quoted = m.groupValues[2]
            val charCount = (quoted.length - 2).coerceAtLeast(0)
            val kind = if (isPassword) ": password" else ""
            "$prefix[typed $charCount chars$kind]"
        }
    }
}
