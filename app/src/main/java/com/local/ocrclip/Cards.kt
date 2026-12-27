package com.local.ocrclip

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID

/** Where the lookup's + buttons put notes: AnkiDroid on this device, or the card service on a home server. */
interface Cards {
    /** Told to the user as it is. */
    class Failure(message: String) : Exception(message)

    /** Whether everything's chosen, so the lookup shows + buttons. */
    val ready: Boolean

    /** Whether there are recordings of words to look in. */
    val hasAudio: Boolean

    /** The fields of the chosen note type. The other calls use the note type this last returned. */
    fun fields(): List<String>
    fun existing(terms: Collection<String>): Set<String>
    fun newestNote(term: String): Anki.Note?

    /** Both store a file and return its media name. [audio] is null when the word has no recording. */
    fun picture(file: File, term: String): String
    fun audio(entry: LocalDictionary.Entry): String?
    fun add(values: List<String>, tags: List<String>)
    fun update(note: Anki.Note, values: List<String>)
}

class DeviceCards(private val context: Context, private val anki: Anki, private val prefs: Prefs) : Cards {
    private var model: Anki.Model? = null

    override val ready get() = prefs.ankiModel >= 0 && anki.installed && anki.permitted

    override val hasAudio get() = LocalAudio.loaded(context)

    override fun fields(): List<String> {
        val chosen = anki.model(prefs.ankiModel)
            ?: throw Cards.Failure("The Anki note type is gone; pick one in OCR Clip's settings")
        model = chosen
        return chosen.fields
    }

    override fun existing(terms: Collection<String>): Set<String> =
        anki.model(prefs.ankiModel)?.let { anki.existing(it.id, AnkiNote.termField(it.fields), terms) } ?: emptySet()

    override fun newestNote(term: String) = model!!.let { anki.newestNote(it, AnkiNote.termField(it.fields), term) }

    override fun picture(file: File, term: String) = anki.addMedia(ShareProvider.screenshot, "ocrclip_$term")

    override fun audio(entry: LocalDictionary.Entry): String? {
        val clip = LocalAudio.find(context, entry.term, entry.reading) ?: return null
        Prefs.lookupAudio(context, clip.extension).writeBytes(clip.bytes)
        return anki.addMedia(ShareProvider.audio(clip.extension), audioName(entry))
    }

    override fun add(values: List<String>, tags: List<String>) =
        anki.addNote(model!!.id, prefs.ankiDeck.takeIf { it >= 0 } ?: Anki.DEFAULT_DECK, values, tags)

    override fun update(note: Anki.Note, values: List<String>) = anki.updateNote(note.id, values)
}

/** A card service on a home server: part of AnkiConnect's protocol, over HTTPS with a sign-in. It syncs by itself. */
class ServerCards(private val prefs: Prefs) : Cards {
    private var fields = emptyList<String>()

    override val ready get() = prefs.ankiServer.isNotEmpty() && prefs.ankiServerModel.isNotEmpty()

    override val hasAudio get() = true

    fun models(): List<String> = strings(ask("modelNames"))

    fun decks(): List<String> = strings(ask("deckNames"))

    override fun fields(): List<String> {
        fields = strings(ask("modelFieldNames", JSONObject().put("modelName", prefs.ankiServerModel)))
        return fields
    }

    /** Waits less than the others: the lookup page stands still meanwhile. */
    override fun existing(terms: Collection<String>): Set<String> {
        if (terms.isEmpty()) return emptySet()
        val field = AnkiNote.termField(strings(ask("modelFieldNames", JSONObject().put("modelName", prefs.ankiServerModel), QUICK_MS)))
        val found = search("(${terms.joinToString(" OR ") { quote("$field:$it") }})", QUICK_MS)
            .mapTo(HashSet()) { it.getJSONObject("fields").getJSONObject(field).getString("value") }
        return terms.filterTo(HashSet()) { it in found }
    }

    override fun newestNote(term: String): Anki.Note? {
        val field = AnkiNote.termField(fields)
        return search(quote("$field:$term"))
            .map { note ->
                val values = note.getJSONObject("fields")
                Anki.Note(note.getLong("noteId"), fields.map { values.optJSONObject(it)?.optString("value") ?: "" })
            }
            .filter { it.fields.getOrNull(fields.indexOf(field)) == term }
            .maxByOrNull { it.id } // note ids are creation times
    }

    override fun picture(file: File, term: String): String = ask("storeMediaFile", JSONObject()
        .put("filename", "ocrclip_$term.jpg")
        .put("data", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))) as String

    override fun audio(entry: LocalDictionary.Entry): String? = ask("storeWordAudio", JSONObject()
        .put("term", entry.term).put("reading", entry.reading).put("filename", audioName(entry))) as? String

    override fun add(values: List<String>, tags: List<String>) {
        ask("addNote", JSONObject()
            .put("requestId", UUID.randomUUID().toString()) // asked again, the server answers with the same card
            .put("note", JSONObject()
                .put("modelName", prefs.ankiServerModel)
                .put("deckName", prefs.ankiServerDeck.ifEmpty { "Default" })
                .put("fields", named(values))
                .put("tags", JSONArray(tags))))
    }

    override fun update(note: Anki.Note, values: List<String>) {
        ask("updateNoteFields", JSONObject().put("note", JSONObject().put("id", note.id).put("fields", named(values))))
    }

    private fun named(values: List<String>) = JSONObject().apply { fields.zip(values) { name, value -> put(name, value) } }

    private fun search(query: String, timeout: Int = CONNECT_MS): List<JSONObject> {
        val ids = ask("findNotes", JSONObject().put("query", "${quote("note:${prefs.ankiServerModel}")} $query"), timeout) as JSONArray
        if (ids.length() == 0) return emptyList()
        val notes = ask("notesInfo", JSONObject().put("notes", ids), timeout) as JSONArray
        return (0 until notes.length()).map { notes.getJSONObject(it) }.filter { it.has("noteId") }
    }

    /** `"field:value"` matching the whole field exactly: Anki reads `*` and `_` as wildcards unless escaped. */
    private fun quote(value: String) = "\"" + value.replace(Regex("[\\\\\"*_]")) { "\\" + it.value } + "\""

    private fun strings(array: Any?): List<String> = (array as JSONArray).let { a -> (0 until a.length()).map { a.getString(it) } }

    private fun ask(action: String, params: JSONObject = JSONObject(), timeout: Int = CONNECT_MS): Any? {
        val body = JSONObject().put("action", action).put("version", 6).put("params", params).toString().toByteArray()
        return try {
            post(body, timeout)
        } catch (e: IOException) {
            // The answer may be all that was lost, and asking again is safe. Not when nothing listens, or for a quick call.
            val lost = (e is SocketTimeoutException || e is SocketException || e is EOFException) && e !is ConnectException
            try {
                if (lost && timeout != QUICK_MS) post(body, timeout) else throw e
            } catch (e: IOException) {
                throw Cards.Failure("The Anki server can't be reached. It only answers at home.")
            }
        }
    }

    private fun post(body: ByteArray, timeout: Int): Any? {
        if (prefs.ankiServer.isEmpty()) throw Cards.Failure("Enter the Anki server's address first")
        val url = runCatching { URL(prefs.ankiServer) }.getOrNull()?.takeIf { it.protocol == "https" }
            ?: throw Cards.Failure("The Anki server's address must start with https://")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = timeout
            conn.readTimeout = if (timeout == QUICK_MS) QUICK_MS * 2 else READ_MS
            conn.instanceFollowRedirects = false
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val signIn = "${prefs.ankiServerUser}:${prefs.ankiServerPassword}".toByteArray()
            conn.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(signIn, Base64.NO_WRAP))
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            when (val code = conn.responseCode) {
                200 -> {}
                401 -> throw Cards.Failure("The Anki server refused the sign-in")
                403 -> throw Cards.Failure("The Anki server only answers at home")
                502, 503, 504 -> throw Cards.Failure("The Anki server isn't running")
                else -> throw Cards.Failure("The Anki server failed (HTTP $code)")
            }
            val reply = JSONObject(conn.inputStream.use { it.readBytes().decodeToString() })
            if (!reply.isNull("error")) throw Cards.Failure(reply.getString("error"))
            return reply.opt("result")?.takeIf { it != JSONObject.NULL }
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val CONNECT_MS = 5_000
        const val READ_MS = 20_000
        const val QUICK_MS = 1_500
    }
}

private fun audioName(entry: LocalDictionary.Entry) =
    if (entry.reading.isEmpty() || entry.reading == entry.term) "ocrclip_${entry.term}" else "ocrclip_${entry.term}_${entry.reading}"
