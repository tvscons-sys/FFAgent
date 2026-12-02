package com.ffassistant.sdk.data

data class AssistantLanguage(
    val code: String,
    val label: String,
    val locale: String
) {
    companion object {
        val options = listOf(
            AssistantLanguage("auto", "Automatic", ""),
            AssistantLanguage("bg", "Български", "bg-BG"),
            AssistantLanguage("hr", "Hrvatski", "hr-HR"),
            AssistantLanguage("cs", "Čeština", "cs-CZ"),
            AssistantLanguage("da", "Dansk", "da-DK"),
            AssistantLanguage("nl", "Nederlands", "nl-NL"),
            AssistantLanguage("en", "English", "en-GB"),
            AssistantLanguage("et", "Eesti", "et-EE"),
            AssistantLanguage("fi", "Suomi", "fi-FI"),
            AssistantLanguage("fr", "Français", "fr-FR"),
            AssistantLanguage("de", "Deutsch", "de-DE"),
            AssistantLanguage("el", "Ελληνικά", "el-GR"),
            AssistantLanguage("hu", "Magyar", "hu-HU"),
            AssistantLanguage("ga", "Gaeilge", "ga-IE"),
            AssistantLanguage("it", "Italiano", "it-IT"),
            AssistantLanguage("lv", "Latviešu", "lv-LV"),
            AssistantLanguage("lt", "Lietuvių", "lt-LT"),
            AssistantLanguage("mt", "Malti", "mt-MT"),
            AssistantLanguage("pl", "Polski", "pl-PL"),
            AssistantLanguage("pt", "Português", "pt-PT"),
            AssistantLanguage("ro", "Română", "ro-RO"),
            AssistantLanguage("sk", "Slovenčina", "sk-SK"),
            AssistantLanguage("sl", "Slovenščina", "sl-SI"),
            AssistantLanguage("es", "Español", "es-ES"),
            AssistantLanguage("sv", "Svenska", "sv-SE")
        )

        fun fromCode(code: String): AssistantLanguage =
            options.firstOrNull { it.code == code } ?: options.first()
    }
}