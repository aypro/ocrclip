package com.local.ocrclip

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.view.KeyEvent
import java.io.File

class Prefs(context: Context) {
    val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val filesDir = context.filesDir

    init {
        // Before fonts were kept side by side, the one loaded font was filesDir/lookup_font.
        val old = File(filesDir, "lookup_font")
        if (old.exists()) {
            fontDir(filesDir).mkdirs()
            old.renameTo(fontFile(filesDir, lookupFontName.ifEmpty { "Custom font" }))
        }
    }

    var hotkey: Int
        get() = sp.getInt("hotkey", KeyEvent.KEYCODE_UNKNOWN)
        set(v) = sp.edit().putInt("hotkey", v).apply()

    /** Optional second hotkey: OCR, then show the translator overlay. KEYCODE_UNKNOWN when unset. */
    var translateHotkey: Int
        get() = sp.getInt("translate_hotkey", KeyEvent.KEYCODE_UNKNOWN)
        set(v) = sp.edit().putInt("translate_hotkey", v).apply()

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    var engine: String
        get() = sp.getString("engine", ENGINE_LOCAL) ?: ENGINE_LOCAL
        set(v) = sp.edit().putString("engine", v).apply()

    var keepNewlines: Boolean
        get() = sp.getBoolean("keep_newlines", false)
        set(v) = sp.edit().putBoolean("keep_newlines", v).apply()

    var copyToClipboard: Boolean
        get() = sp.getBoolean("copy_to_clipboard", true)
        set(v) = sp.edit().putBoolean("copy_to_clipboard", v).apply()

    var showToast: Boolean
        get() = sp.getBoolean("show_toast", true)
        set(v) = sp.edit().putBoolean("show_toast", v).apply()

    /**
     * What happens after a capture: DICT_OFF, DICT_OVERLAY or DICT_LOCAL. Everything stays over the game (or on the
     * [secondScreen]), so the browser mode older builds had (and their on/off switch, which opened the browser) now
     * means the overlay.
     */
    var dictionaryMode: String
        get() = when (val mode = sp.getString("dictionary_mode", null)) {
            null -> if (sp.getBoolean("open_dictionary", false)) DICT_OVERLAY else DICT_OFF
            DICT_OFF, DICT_LOCAL -> mode
            else -> DICT_OVERLAY
        }
        set(v) = sp.edit().putString("dictionary_mode", v).remove("open_dictionary").apply()

    /**
     * Show lookups and translations on a second screen (the Retroid Dual Screen Add-on) while one is attached, instead
     * of over the game. They never take key focus there, so the gamepad stays with the game.
     */
    var secondScreen: Boolean
        get() = sp.getBoolean("second_screen", false)
        set(v) = sp.edit().putBoolean("second_screen", v).apply()

    /** `{text}` is replaced with the URL-encoded result; without it the text is appended. */
    var dictionaryUrl: String
        get() = sp.getString("dictionary_url", DEFAULT_DICTIONARY_URL) ?: DEFAULT_DICTIONARY_URL
        set(v) = sp.edit().putString("dictionary_url", v).apply()

    /**
     * Local dictionary titles in display order; ones not listed follow in build order. Kept by title, not in the
     * database, so a database rebuilt on the PC keeps the user's order.
     */
    var dictionaryOrder: List<String>
        get() = (sp.getString("dictionary_order", "") ?: "").split('\n').filter { it.isNotEmpty() }
        set(v) = sp.edit().putString("dictionary_order", v.joinToString("\n")).apply()

    /** Titles of local dictionaries the user turned off. */
    var disabledDictionaries: Set<String>
        get() = sp.getStringSet("disabled_dictionaries", null)?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("disabled_dictionaries", v).apply()

    /** Same `{text}` rules as [dictionaryUrl]; used by the translate hotkey. */
    var translateUrl: String
        get() = sp.getString("translate_url", DEFAULT_TRANSLATE_URL) ?: DEFAULT_TRANSLATE_URL
        set(v) = sp.edit().putString("translate_url", v).apply()

    /**
     * What the translate hotkey uses: [TRANSLATE_DEEPL] (the offline model is its fallback when a request fails) or
     * [TRANSLATE_OFFLINE] (DeepL is never called). The translator page is the last resort of both.
     */
    var translateEngine: String
        get() = sp.getString("translate_engine", TRANSLATE_DEEPL) ?: TRANSLATE_DEEPL
        set(v) = sp.edit().putString("translate_engine", v).apply()

    /** File name of the loaded translation model ([LocalTranslator.file]), only shown. */
    var translateModelName: String
        get() = sp.getString("translate_model_name", "") ?: ""
        set(v) = sp.edit().putString("translate_model_name", v).apply()

    /** DeepL API key for the translate popup; empty means the offline model or the translator page instead. */
    var deeplKey: String
        get() = sp.getString("deepl_key", "") ?: ""
        set(v) = sp.edit().putString("deepl_key", v).apply()

    /** DeepL target language code, e.g. EN-US, EN-GB or DE. */
    var deeplTarget: String
        get() = sp.getString("deepl_target", DEFAULT_DEEPL_TARGET) ?: DEFAULT_DEEPL_TARGET
        set(v) = sp.edit().putString("deepl_target", v).apply()

    /** Name of the font picked for Japanese text in the lookup page (see [fontDir]); empty means the system font. */
    var lookupFontName: String
        get() = sp.getString("lookup_font", "") ?: ""
        set(v) = sp.edit().putString("lookup_font", v).apply()

    /** The picked font's file, or null for the system font or if it was removed. */
    val lookupFont: File?
        get() = lookupFontName.takeIf { it.isNotEmpty() }?.let { fontFile(filesDir, it) }?.takeIf { it.exists() }

    /** Where the lookup's + buttons add notes: AnkiDroid ([ANKI_DEVICE]) or the card service at [ankiServer]. */
    var ankiTarget: String
        get() = sp.getString("anki_target", ANKI_DEVICE) ?: ANKI_DEVICE
        set(v) = sp.edit().putString("anki_target", v).apply()

    var ankiServer: String
        get() = sp.getString("anki_server", "") ?: ""
        set(v) = sp.edit().putString("anki_server", v).apply()

    var ankiServerUser: String
        get() = sp.getString("anki_server_user", "") ?: ""
        set(v) = sp.edit().putString("anki_server_user", v).apply()

    var ankiServerPassword: String
        get() = sp.getString("anki_server_password", "") ?: ""
        set(v) = sp.edit().putString("anki_server_password", v).apply()

    /** The server's note type and deck, by name; ids are only known to AnkiDroid here. */
    var ankiServerModel: String
        get() = sp.getString("anki_server_model", "") ?: ""
        set(v) = sp.edit().putString("anki_server_model", v).apply()

    var ankiServerDeck: String
        get() = sp.getString("anki_server_deck", "") ?: ""
        set(v) = sp.edit().putString("anki_server_deck", v).apply()

    /** AnkiDroid note type the lookup's + buttons add to; -1 until one is picked. The name is only shown. */
    var ankiModel: Long
        get() = sp.getLong("anki_model", -1)
        set(v) = sp.edit().putLong("anki_model", v).apply()

    var ankiModelName: String
        get() = sp.getString("anki_model_name", "") ?: ""
        set(v) = sp.edit().putString("anki_model_name", v).apply()

    /** AnkiDroid deck for new notes; -1 means Anki's Default deck. */
    var ankiDeck: Long
        get() = sp.getLong("anki_deck", -1)
        set(v) = sp.edit().putLong("anki_deck", v).apply()

    var ankiDeckName: String
        get() = sp.getString("anki_deck_name", "") ?: ""
        set(v) = sp.edit().putString("anki_deck_name", v).apply()

    /** Space-separated tags for new notes. */
    var ankiTags: String
        get() = sp.getString("anki_tags", DEFAULT_ANKI_TAGS) ?: DEFAULT_ANKI_TAGS
        set(v) = sp.edit().putString("anki_tags", v).apply()

    /** Whether [BridgeService] runs, so satori-web in this device's browser can add cards to AnkiDroid. */
    var ankiBridge: Boolean
        get() = sp.getBoolean("anki_bridge", false)
        set(v) = sp.edit().putBoolean("anki_bridge", v).apply()

    var lastResult: String
        get() = sp.getString("last_result", "") ?: ""
        set(v) = sp.edit().putString("last_result", v).apply()

    /** Capture region as fractions (0..1) of the screen, or null for full screen. */
    var region: RectF?
        get() = if (!sp.contains("region_l")) null else RectF(
            sp.getFloat("region_l", 0f), sp.getFloat("region_t", 0f),
            sp.getFloat("region_r", 1f), sp.getFloat("region_b", 1f),
        )
        set(v) {
            val e = sp.edit()
            if (v == null) {
                e.remove("region_l").remove("region_t").remove("region_r").remove("region_b")
            } else {
                e.putFloat("region_l", v.left).putFloat("region_t", v.top)
                    .putFloat("region_r", v.right).putFloat("region_b", v.bottom)
            }
            e.apply()
        }

    companion object {
        const val ENGINE_LOCAL = "local"
        const val ENGINE_LENS = "lens"
        const val DICT_OFF = "off"
        const val DICT_OVERLAY = "overlay"
        const val DICT_LOCAL = "local"
        const val TRANSLATE_DEEPL = "deepl"
        const val TRANSLATE_OFFLINE = "offline"
        const val DEFAULT_DICTIONARY_URL = "https://jisho.hlorenzi.com/search/{text}"
        const val DEFAULT_TRANSLATE_URL = "https://www.deepl.com/translator#ja/en/{text}"
        const val DEFAULT_DEEPL_TARGET = "EN-US"
        const val DEFAULT_ANKI_TAGS = "ocrclip"
        const val ANKI_DEVICE = "device"
        const val ANKI_SERVER = "server"

        fun lastScreenshot(context: Context) = File(context.cacheDir, "last_screenshot.jpg")

        /**
         * The screenshot of the capture the lookup page shows, for Anki. A copy, because on the second screen the page
         * stays up through later captures (one that finds no text leaves it in place).
         */
        fun lookupScreenshot(context: Context) = File(context.cacheDir, "lookup_screenshot.jpg")

        /** The recording of the word an Anki note is being added for, on its way to AnkiDroid. */
        fun lookupAudio(context: Context, extension: String) = File(context.cacheDir, "lookup_audio.$extension")

        /** Loaded fonts, one file each, named after the font. */
        fun fontDir(filesDir: File) = File(filesDir, "fonts")

        fun fontFile(filesDir: File, name: String) = File(fontDir(filesDir), name.replace('/', '_'))

        /** `{text}` in [template] is replaced with the URL-encoded text; without it the text is appended. */
        fun fillTemplate(template: String, text: String): String {
            val encoded = Uri.encode(text)
            return if ("{text}" in template) template.replace("{text}", encoded) else template + encoded
        }

        fun keyName(code: Int): String =
            if (code == KeyEvent.KEYCODE_UNKNOWN) "not set"
            else KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
    }
}
