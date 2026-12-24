package com.local.ocrclip

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Lets the satori-web page in this device's browser add cards to AnkiDroid: a small HTTP server on the loopback
 * address that answers the part of AnkiConnect's protocol (version 6) the page uses, on AnkiConnect's port, so the page
 * talks to desktop Anki and to this in the same way. `storeWordAudio` is its own, for the recordings in [LocalAudio].
 *
 * Only [ORIGIN] gets answers. A browser can't fake its Origin header, but another app on the device can.
 */
class AnkiBridge(private val context: Context) {
    private class Failure(message: String) : Exception(message)

    private class Request(val method: String, val headers: Map<String, String>, val body: ByteArray)

    private class BadRequest(val status: String) : Exception(status)

    private val anki = Anki(context)
    private val server = ServerSocket()
    private val workers = Executors.newFixedThreadPool(MAX_CONNECTIONS)

    /** Takes the port, throwing when another app has it, and starts answering. */
    fun start() {
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), PORT))
        } catch (e: Exception) {
            stop()
            throw e
        }
        mediaDir(context).deleteRecursively() // left over if the app was killed while adding a card
        Thread({
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    if (!server.isClosed) Log.w(TAG, "accept", e)
                    continue
                }
                try {
                    workers.execute { serve(socket) }
                } catch (e: Exception) { // stopping
                    socket.close()
                }
            }
        }, "anki-bridge").start()
    }

    fun stop() {
        runCatching { server.close() }
        workers.shutdown()
    }

    // ---- HTTP ----

    /** One request per connection. Nothing thrown here may reach the hotkey service, which shares the process. */
    private fun serve(socket: Socket) = try {
        socket.use {
            it.soTimeout = TIMEOUT_MS
            try {
                val request = read(BufferedInputStream(it.getInputStream()))
                if (request != null) answer(it, request)
            } catch (e: BadRequest) {
                respond(it, e.status, null, "")
            }
        }
    } catch (e: Throwable) {
        Log.w(TAG, "request", e)
    }

    private fun answer(socket: Socket, request: Request) {
        val origin = request.headers["origin"]
        when {
            origin != ORIGIN || request.headers["host"] !in HOSTS -> respond(socket, "403 Forbidden", null, "")
            // Asked before a request by browsers that check whether a site may reach the device itself.
            request.method == "OPTIONS" -> respond(socket, "204 No Content", origin, "")
            request.method != "POST" -> respond(socket, "405 Method Not Allowed", origin, "")
            else -> respond(socket, "200 OK", origin, reply(String(request.body)).toString())
        }
    }

    /** The request, or null when the browser opened the connection without using it. */
    private fun read(input: InputStream): Request? {
        val first = line(input, MAX_HEADERS) ?: return null
        val headers = HashMap<String, String>()
        var size = first.length
        while (true) {
            val line = line(input, MAX_HEADERS - size) ?: throw BadRequest("400 Bad Request")
            if (line.isEmpty()) break
            size += line.length
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        if ("transfer-encoding" in headers) throw BadRequest("411 Length Required")
        val length = headers["content-length"]?.let { it.toLongOrNull() ?: throw BadRequest("400 Bad Request") } ?: 0
        if (length !in 0..MAX_BODY) throw BadRequest("413 Content Too Large")
        // Not read for a stranger, so another site can't make this hold megabytes.
        if (headers["origin"] != ORIGIN) return Request(first.substringBefore(' '), headers, ByteArray(0))
        val body = input.readNBytesCompat(length.toInt())
        return Request(first.substringBefore(' '), headers, body)
    }

    private fun line(input: InputStream, max: Int): String? {
        val out = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (out.isEmpty()) null else throw BadRequest("400 Bad Request")
            if (c == '\n'.code) return out.toString().trimEnd('\r')
            if (out.length >= max) throw BadRequest("431 Request Header Fields Too Large")
            out.append(c.toChar())
        }
    }

    /** InputStream.readNBytes needs Android 13. */
    private fun InputStream.readNBytesCompat(length: Int): ByteArray {
        val body = ByteArray(length)
        var at = 0
        while (at < length) {
            val n = read(body, at, length - at)
            if (n < 0) throw BadRequest("400 Bad Request")
            at += n
        }
        return body
    }

    private fun respond(socket: Socket, status: String, origin: String?, body: String) {
        val bytes = body.toByteArray()
        val head = buildString {
            append("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: ${bytes.size}\r\nVary: Origin\r\n")
            if (bytes.isNotEmpty()) append("Content-Type: application/json; charset=utf-8\r\n")
            if (origin != null) {
                append("Access-Control-Allow-Origin: $origin\r\n")
                append("Access-Control-Allow-Methods: POST\r\nAccess-Control-Allow-Headers: Content-Type\r\n")
                append("Access-Control-Allow-Private-Network: true\r\n")
            }
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(head.toByteArray() + bytes)
            flush()
        }
    }

    // ---- AnkiConnect ----

    private fun reply(body: String): JSONObject {
        val (result, error) = try {
            val request = JSONObject(body)
            val action = request.getString("action")
            if (action != "version" && anki.installed && anki.permitted) awaitAnki()
            run(action, request.optJSONObject("params") ?: JSONObject()) to null
        } catch (e: SecurityException) {
            null to NEEDS_ACCESS
        } catch (e: Exception) {
            if (e !is Failure) Log.w(TAG, "action", e)
            null to (e.message ?: e.javaClass.simpleName)
        }
        return JSONObject().put("result", result ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL)
    }

    /**
     * When AnkiDroid isn't running, the first query starts it, and its provider then fails until the app has finished
     * starting. So a cheap query is repeated until it works, before anything that would add or change a card.
     */
    private fun awaitAnki() {
        val end = SystemClock.elapsedRealtime() + ANKI_START_MS
        while (true) {
            try {
                anki.note(0)
                return
            } catch (e: Exception) {
                if (e is SecurityException || SystemClock.elapsedRealtime() > end) throw e
                Thread.sleep(200)
            }
        }
    }

    private fun run(action: String, params: JSONObject): Any? = when (action) {
        "version" -> VERSION
        "requestPermission" -> when {
            !anki.installed -> throw Failure("AnkiDroid isn't installed.")
            !anki.permitted -> throw Failure(NEEDS_ACCESS)
            // `bridge` tells the page it isn't talking to AnkiConnect.
            else -> JSONObject().put("permission", "granted").put("version", VERSION).put("bridge", "ocrclip")
        }
        "findNotes" -> JSONArray(anki.search(params.getString("query").ifBlank { throw Failure("The search is empty.") }))
        "notesInfo" -> {
            val ids = params.getJSONArray("notes")
            JSONArray((0 until ids.length()).map { info(ids.getLong(it)) })
        }
        "addNote" -> addNote(params.getJSONObject("note"))
        "updateNoteFields" -> {
            val note = params.getJSONObject("note")
            val old = anki.note(note.getLong("id")) ?: throw Failure("That card isn't in Anki anymore.")
            anki.updateNote(old.id, fields(modelOf(old), old.fields, note.getJSONObject("fields")))
            null
        }
        "storeMediaFile" -> {
            val name = params.getString("filename")
            val data = params.optString("data").ifEmpty { throw Failure("Only files sent as data can be stored.") }
            store(name.substringBeforeLast('.'), name.substringAfterLast('.', "").lowercase(), Base64.decode(data, Base64.DEFAULT))
        }
        "storeWordAudio" -> if (!LocalAudio.loaded(context)) null else {
            LocalAudio.find(context, params.getString("term"), params.optString("reading"))
                ?.let { store(params.getString("filename"), it.extension, it.bytes) }
        }
        else -> throw Failure("unsupported action")
    }

    private fun info(id: Long): JSONObject {
        val note = anki.note(id) ?: return JSONObject()
        val model = modelOf(note)
        val fields = JSONObject()
        model.fields.forEachIndexed { i, name ->
            fields.put(name, JSONObject().put("value", note.fields.getOrElse(i) { "" }).put("order", i))
        }
        return JSONObject().put("noteId", id).put("modelName", model.name).put("fields", fields)
    }

    private fun addNote(note: JSONObject): Long? {
        val modelName = note.getString("modelName")
        val deckName = note.getString("deckName")
        // Neither is made here: a deck made on two devices before they sync ends up as two decks.
        val model = anki.models().firstOrNull { it.name == modelName }
            ?: throw Failure("AnkiDroid has no note type “$modelName”. Sync it first.")
        val deck = anki.decks().firstOrNull { it.name == deckName }
            ?: throw Failure("AnkiDroid has no deck “$deckName”. Sync it first.")
        val values = fields(model, List(model.fields.size) { "" }, note.getJSONObject("fields"))
        val tags = note.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.getString(it) } } ?: emptyList()
        anki.addNote(model.id, deck.id, values, tags)
        // The provider doesn't say which note it added.
        return runCatching { anki.newestNote(model, model.fields[0], values[0])?.id }.getOrNull()
    }

    private fun modelOf(note: Anki.Note) = anki.model(note.model) ?: throw Failure("The card's note type is gone.")

    /** [old] with the fields named in [new] replaced; names [model] doesn't have are ignored, as in AnkiConnect. */
    private fun fields(model: Anki.Model, old: List<String>, new: JSONObject): List<String> =
        model.fields.mapIndexed { i, name -> if (new.has(name)) new.getString(name) else old.getOrElse(i) { "" } }

    /** Hands [bytes] to AnkiDroid and returns the name it stored them under, which has its own idea of the extension. */
    private fun store(name: String, extension: String, bytes: ByteArray): String {
        if (extension !in LocalAudio.TYPES) throw Failure("Only audio files can be stored.")
        val file = File(mediaDir(context).apply { mkdirs() }, "${UUID.randomUUID()}.$extension")
        try {
            file.writeBytes(bytes)
            return anki.addMedia(ShareProvider.bridge(file.name), name.replace('/', '_'))
        } finally {
            file.delete()
        }
    }

    companion object {
        const val PORT = 8765
        const val ORIGIN = "https://satori.aypro.icu"
        private val HOSTS = setOf("127.0.0.1:$PORT", "localhost:$PORT")
        private const val TAG = "AnkiBridge"
        private const val VERSION = 6
        private const val NEEDS_ACCESS = "OCR Clip may not use AnkiDroid yet. Allow it in OCR Clip, Lookup → Cards from Satori."
        private const val MAX_CONNECTIONS = 6
        private const val TIMEOUT_MS = 10_000
        private const val ANKI_START_MS = 8_000
        private const val MAX_HEADERS = 16 * 1024
        private const val MAX_BODY = 8L * 1024 * 1024

        /** Files on their way to AnkiDroid, apart from the lookup's own. */
        fun mediaDir(context: Context) = File(context.cacheDir, "bridge")
    }
}
