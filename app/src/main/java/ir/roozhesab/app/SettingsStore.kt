package ir.roozhesab.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Small preferences store for editable categories and bank sender-prefix mappings. */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("roozhesab_settings", Context.MODE_PRIVATE)

    /** User-selected appearance; false=light, true=dark. */
    fun isDarkTheme(): Boolean = prefs.getBoolean(KEY_DARK_THEME, false)

    fun setDarkTheme(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_THEME, enabled).apply()
    }
    fun fontScale(): Float = prefs.getFloat(KEY_FONT_SCALE, 1.0f).coerceIn(0.85f, 1.3f)
    fun setFontScale(value: Float) { prefs.edit().putFloat(KEY_FONT_SCALE, value.coerceIn(0.85f, 1.3f)).apply() }

    fun categories(): List<String> = (prefs.getStringSet(KEY_CATEGORIES, null)?.toList()
        ?: DEFAULT_CATEGORIES).distinct().sortedWith(compareBy { DEFAULT_CATEGORIES.indexOf(it).let { i -> if (i < 0) 1000 else i } })

    fun addCategory(name: String) {
        val clean = name.trim()
        if (clean.isBlank()) return
        prefs.edit().putStringSet(KEY_CATEGORIES, (categories() + clean).toSet()).apply()
    }

    fun removeCategory(name: String) {
        val remaining = categories().filterNot { it == name }
        if (remaining.isNotEmpty()) prefs.edit().putStringSet(KEY_CATEGORIES, remaining.toSet()).apply()
    }

    fun bankMappings(): Map<String, String> {
        val all = prefs.all
        return all.filterKeys { it.startsWith(BANK_PREFIX) }
            .mapKeys { it.key.removePrefix(BANK_PREFIX) }
            .mapValues { it.value as? String ?: "" }
            .filterValues { it.isNotBlank() }
    }

    fun excludedSenders(): Set<String> = prefs.getStringSet(KEY_EXCLUDED_SENDERS, emptySet())?.toSet() ?: emptySet()

    fun setSenderExcluded(sender: String, excluded: Boolean) {
        val key = sender.trim()
        if (key.isBlank()) return
        val updated = excludedSenders().toMutableSet()
        if (excluded) updated.add(key) else updated.remove(key)
        prefs.edit().putStringSet(KEY_EXCLUDED_SENDERS, updated).apply()
    }

    fun saveBank(sender: String, bankName: String) {
        val key = sender.trim()
        val name = bankName.trim()
        if (key.isNotBlank() && name.isNotBlank()) prefs.edit().putString(BANK_PREFIX + key, name).apply()
    }

    fun removeBank(sender: String) { prefs.edit().remove(BANK_PREFIX + sender).apply() }


    fun toBackupJson(): JSONObject = JSONObject().apply {
        put("darkTheme", isDarkTheme())
        put("fontScale", fontScale())
        put("categories", JSONArray(categories()))
        val bankJson = JSONObject()
        bankMappings().forEach { (sender, name) -> bankJson.put(sender, name) }
        put("banks", bankJson)
        put("excludedSenders", JSONArray(excludedSenders().toList()))
    }

    fun restoreFromBackup(json: JSONObject) {
        val restoredCategories = json.optJSONArray("categories")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }.toSet()
        }?.ifEmpty { DEFAULT_CATEGORIES.toSet() } ?: DEFAULT_CATEGORIES.toSet()
        val restoredBanks = json.optJSONObject("banks")
        val restoredExcluded = json.optJSONArray("excludedSenders")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }.toSet()
        } ?: emptySet()
        val editor = prefs.edit().clear()
            .putBoolean(KEY_DARK_THEME, json.optBoolean("darkTheme", false))
            .putFloat(KEY_FONT_SCALE, json.optDouble("fontScale", 1.0).toFloat().coerceIn(0.85f, 1.3f))
            .putStringSet(KEY_CATEGORIES, restoredCategories)
            .putStringSet(KEY_EXCLUDED_SENDERS, restoredExcluded)
        if (restoredBanks != null) {
            restoredBanks.keys().forEach { key ->
                val value = restoredBanks.optString(key)
                if (key.isNotBlank() && value.isNotBlank()) editor.putString(BANK_PREFIX + key, value)
            }
        }
        editor.apply()
    }

    companion object {
        private const val KEY_DARK_THEME = "dark_theme_enabled"
        private const val KEY_FONT_SCALE = "font_scale"
        private const val KEY_CATEGORIES = "expense_categories"
        private const val BANK_PREFIX = "bank_sender_"
        private const val KEY_EXCLUDED_SENDERS = "excluded_sms_senders"
        val DEFAULT_CATEGORIES = listOf("خوراک و رستوران", "حمل‌ونقل", "خرید خانه", "قبوض و خدمات", "درمان", "تفریح", "پوشاک", "آموزش", "کارمزد بانکی", "سایر")
    }
}
