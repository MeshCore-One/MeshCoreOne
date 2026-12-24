package one.meshcore.theme

enum class AppColorSchemePreference(val rawValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        fun fromRaw(raw: String?): AppColorSchemePreference {
            if (raw == null) return SYSTEM
            return entries.firstOrNull { it.rawValue == raw } ?: SYSTEM
        }
    }
}
