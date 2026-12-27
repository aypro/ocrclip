"""
Anki through AnkiConnect (desktop Anki's add-on, in place of AnkiDroid's content provider in Anki.kt), and word
recordings from the Local Audio Server for Yomichan add-on running in the same Anki.

With `anki_target` "server", both come from a card service on a home server instead, which answers the same requests and
needs no Anki here.
"""

import base64
import http.client
import json
import urllib.error
import urllib.parse
import urllib.request
import uuid


SYNC_TIMEOUT = 300


class AnkiError(Exception):
    pass


class AudioUnavailable(Exception):
    """The audio server couldn't be asked, as opposed to having no recording of the word."""


class Anki:
    def __init__(self, config):
        self.config = config

    @property
    def server(self) -> bool:
        return self.config["anki_target"] == "server"

    def invoke(self, action: str, timeout: float = 10, **params):
        body = json.dumps({"action": action, "version": 6, "params": params}).encode()
        if self.server:
            return self._ask_server(body)
        request = urllib.request.Request(self.config["anki_connect"], data=body,
                                         headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                reply = json.loads(response.read())
        except TimeoutError as e:  # connected, but no answer in time
            raise AnkiError("Anki didn't answer in time") from e
        except (urllib.error.URLError, ConnectionError) as e:
            if isinstance(getattr(e, "reason", None), TimeoutError):
                raise AnkiError("Anki didn't answer in time") from e
            raise AnkiError("Anki isn't running (AnkiConnect can't be reached)") from e
        if reply.get("error"):
            raise AnkiError(reply["error"])
        return reply.get("result")

    def _ask_server(self, body: bytes, again: bool = True):
        if not self.config["anki_server"]:
            raise AnkiError('Set "anki_server" in ~/.config/ocrclip/settings.json')
        sign_in = f"{self.config['anki_server_user']}:{self.config['anki_server_password']}".encode()
        request = urllib.request.Request(self.config["anki_server"], data=body, headers={
            "Content-Type": "application/json", "Authorization": "Basic " + base64.b64encode(sign_in).decode()})
        try:
            with urllib.request.urlopen(request, timeout=20) as response:
                reply = json.loads(response.read())
        except urllib.error.HTTPError as e:
            raise AnkiError({
                401: "The Anki server refused the sign-in", 403: "The Anki server only answers at home",
                502: "The Anki server isn't running", 503: "The Anki server isn't running", 504: "The Anki server isn't running",
            }.get(e.code, f"The Anki server failed (HTTP {e.code})")) from e
        except (OSError, http.client.HTTPException) as e:
            # The answer may be all that was lost. Asking again is safe: cards carry a request ID.
            lost = isinstance(e, (TimeoutError, ConnectionResetError, http.client.HTTPException))
            if again and lost:
                return self._ask_server(body, again=False)
            raise AnkiError("The Anki server can't be reached") from e
        except ValueError as e:
            raise AnkiError("The Anki server's answer couldn't be read") from e
        if reply.get("error"):
            raise AnkiError(reply["error"])
        return reply.get("result")

    def sync(self):
        """Anki's own sync with AnkiWeb, collection and media. Blocks until it's done."""
        # A full sync waits for the user to pick upload or download in Anki's window, hence the long wait.
        self.invoke("sync", timeout=SYNC_TIMEOUT)

    @property
    def ready(self) -> bool:
        """Whether a note type is chosen, so the lookup page shows + buttons."""
        return bool(self.config["anki_model"])

    def fields(self, model: str) -> list:
        return self.invoke("modelFieldNames", modelName=model)

    def existing(self, model: str, field: str, terms) -> set:
        """Which of [terms] already have a note of [model] with exactly that [field]."""
        terms = list(terms)
        if not terms:
            return set()
        query = f'"note:{_quote(model)}" (' + " OR ".join(f'"{_quote(f"{field}:{t}")}"' for t in terms) + ")"
        ids = self.invoke("findNotes", query=query)
        if not ids:
            return set()
        found = {n["fields"].get(field, {}).get("value") for n in self.invoke("notesInfo", notes=ids)}
        return {t for t in terms if t in found}

    def newest_note(self, model: str, field: str, value: str) -> dict | None:
        """
        The newest note of [model] whose [field] is exactly [value] (the one the duplicate check found), as notesInfo
        gives it, with its field values as a plain dict under "values"; None if there's none.
        """
        ids = self.invoke("findNotes", query=f'"note:{_quote(model)}" "{_quote(f"{field}:{value}")}"')
        notes = [n for n in self.invoke("notesInfo", notes=ids) if n["fields"].get(field, {}).get("value") == value] \
            if ids else []
        if not notes:
            return None
        note = max(notes, key=lambda n: n["noteId"])  # note ids are creation times
        note["values"] = {name: f["value"] for name, f in note["fields"].items()}
        return note

    def update_fields(self, note_id: int, fields: dict):
        self.invoke("updateNoteFields", note={"id": note_id, "fields": fields})

    def store_media(self, name: str, data: bytes) -> str:
        """Stores [data] under [name] (replacing a file of that name) and returns the name Anki gave it."""
        return self.invoke("storeMediaFile", filename=name, data=base64.b64encode(data).decode())

    def add_note(self, model: str, fields: dict, tags: list):
        deck = self.config["anki_deck"] or "Default"
        request = {"requestId": str(uuid.uuid4())} if self.server else {}  # AnkiConnect refuses what it doesn't know
        self.invoke("addNote", **request, note={
            "deckName": deck, "modelName": model, "fields": fields, "tags": tags,
            "options": {"allowDuplicate": True},  # the page asks for a second tap first
        })

    def store_audio(self, term: str, reading: str) -> str | None:
        """Stores the word's first recording and returns its media name; None when it has none. Raises as [audio] does."""
        name = f"ocrclip_{term}" if not reading or reading == term else f"ocrclip_{term}_{reading}"
        if self.server:
            try:
                return self.invoke("storeWordAudio", term=term, reading=reading, filename=name)
            except AnkiError as e:
                raise AudioUnavailable(str(e)) from e
        clip = self.audio(term, reading)
        return self.store_media(f"{name}.{clip[1]}", clip[0]) if clip else None

    def audio(self, term: str, reading: str) -> tuple[bytes, str] | None:
        """
        The word's first recording in the add-on's source order (NHK, Shinmeikai, Forvo, JPod), and its extension;
        None when it has no recording. Raises AudioUnavailable when the server can't be asked, so that isn't taken
        for a word without one.
        """
        query = {"term": term}
        if reading:
            query["reading"] = reading
        url = self.config["local_audio"].rstrip("/") + "/?" + urllib.parse.urlencode(query)
        try:
            with urllib.request.urlopen(url, timeout=10) as response:
                sources = json.loads(response.read()).get("audioSources") or []
            if not sources:
                return None
            # Forvo's file URLs hold the word itself (/forvo/<user>/<word>.opus), which urllib won't send unquoted.
            file_url = urllib.parse.quote(sources[0]["url"], safe=":/?&=%#@")
            with urllib.request.urlopen(file_url, timeout=10) as response:
                data = response.read()
        except urllib.error.HTTPError as e:
            raise AudioUnavailable(f"the Local Audio Server failed (HTTP {e.code})") from e
        except (urllib.error.URLError, ConnectionError, TimeoutError) as e:
            raise AudioUnavailable("the Local Audio Server isn't reachable") from e
        except (ValueError, KeyError, TypeError) as e:
            raise AudioUnavailable("the Local Audio Server's answer couldn't be read") from e
        path = urllib.parse.urlparse(sources[0]["url"]).path
        extension = path.rsplit(".", 1)[-1].lower() if "." in path.rsplit("/", 1)[-1] else "mp3"
        return data, extension


def _quote(value: str) -> str:
    """Matches the whole field exactly: Anki reads * and _ as wildcards unless escaped."""
    return "".join("\\" + c if c in '\\"*_' else c for c in value)
