package com.freefall.android.core.security

/**
 * Android counterpart to Freefall v0.4.0 `PasswordManagers.swift`.
 *
 * Identifies password managers, credential vaults, authenticator apps, and Android
 * system password/autofill screens so Freefall blacks out their frames and suppresses
 * their accessibility element tables (on whole screen and in Private mode).
 */
object PasswordManagerDetector {
    val PACKAGE_IDS: Set<String> = setOf(
        // 1Password
        "com.1password.android",
        "com.agilebits.onepassword",
        // Bitwarden
        "com.x8bit.bitwarden",
        "com.x8bit.bitwarden.beta",
        // KeePass family
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.kunzisoft.keepass.pro",
        // Dashlane, LastPass, Proton Pass, NordPass, Enpass, RoboForm, Keeper
        "com.dashlane",
        "com.lastpass.lpandroid",
        "proton.android.pass",
        "com.nordpass.android.app.password.manager",
        "io.enpass.app",
        "com.siber.roboform",
        "com.callpod.android_apps.keeper",
        // Samsung Pass & Android system credential / biometric prompts
        "com.samsung.android.samsungpass",
        "com.samsung.android.samsungpassautofill",
        "com.android.credentialmanager",
        "com.google.android.gms.auth.api.credentials",
        // OTP / 2FA authenticators
        "com.google.android.apps.authenticator2",
        "com.beemdevelopment.aegis",
        "com.authy.authy",
        "com.azure.authenticator"
    )

    private val SQUASHED_NAME_PREFIXES = listOf(
        "1password", "bitwarden", "keepass", "dashlane", "lastpass",
        "protonpass", "nordpass", "enpass", "samsungpass", "passwords",
        "authenticator", "aegis", "authy"
    )

    private val SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.google.android.gms"
    )

    fun isPasswordManager(
        packageName: String?,
        appName: String? = null,
        windowTitle: String? = null
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase()
        if (pkg != null) {
            if (pkg in PACKAGE_IDS) return true
            if (pkg.contains("password") || pkg.contains("keepass") || pkg.contains("bitwarden") || pkg.contains("1password")) {
                return true
            }
            if (pkg in SETTINGS_PACKAGES && isPasswordsPane(windowTitle)) {
                return true
            }
        }
        val squashedApp = squash(appName)
        if (squashedApp.isNotEmpty() && SQUASHED_NAME_PREFIXES.any { squashedApp.startsWith(it) }) {
            return true
        }
        return false
    }

    fun isPasswordsPane(windowTitle: String?): Boolean {
        val sq = squash(windowTitle)
        return sq.contains("password") || sq.contains("autofill") ||
            sq.contains("passkey") || sq.contains("비밀번호") || sq.contains("패스키")
    }

    /**
     * Returns true when Freefall must hide the accessibility element table completely:
     * - active password manager (when hiding is enabled)
     * - Android Settings Passwords/Passkeys pane (always)
     * - a secure/password input field currently has focus (always)
     */
    fun shouldHideElementTable(
        packageName: String?,
        appName: String?,
        windowTitle: String?,
        hasFocusedPasswordField: Boolean,
        hidePasswordManagers: Boolean
    ): Boolean {
        if (hasFocusedPasswordField) return true
        if (packageName?.lowercase() in SETTINGS_PACKAGES && isPasswordsPane(windowTitle)) return true
        if (!hidePasswordManagers) return false
        return isPasswordManager(packageName, appName, windowTitle)
    }

    private fun squash(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return buildString {
            for (ch in raw.lowercase()) {
                if (ch.isLetterOrDigit()) append(ch)
            }
        }
    }
}
