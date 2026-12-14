#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Scan a dedicated folder of MP3s on Windows and send its verified snapshot over USB."""

import argparse
from contextlib import ExitStack, contextmanager
import ctypes
from ctypes import wintypes
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import unicodedata


PACKAGE = "io.github.atlasdevlab.evomusica"
INBOX = "files/usb-inbox"
DEFAULT_MODEL = "2209116AG"
DEFAULT_CLAMSCAN = Path(r"C:\Program Files\Codex VM Tools\Trasferimento\ClamAV\clamscan.exe")
DEFAULT_DATABASE = Path(r"C:\ProgramData\Codex VM Tools\Firme")
MAX_FILES = 100
MAX_BYTES = 512 * 1024 * 1024
MAX_DB_DAYS = 2
CHUNK_SIZE = 1024 * 1024
REMOTE_RESULT_LIMIT = 8192
ADB_TIMEOUT = 30
UPLOAD_TIMEOUT = 600
SCAN_TIMEOUT = 1200
NTFS_REPARSE_POINT = 0x400
WINDOWS_RESERVED = re.compile(r"(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]|CONIN\$|CONOUT\$)\Z", re.I)


class WorkflowError(Exception):
    """The workflow has stopped without approving a new batch."""


class AdbError(WorkflowError):
    """The negotiated USB transport did not complete a command."""


class ImportRejected(WorkflowError):
    """EvoMusica has issued a terminal rejection receipt."""


class DeliveryPending(Exception):
    """A complete batch is ready on the device and awaits an import receipt."""

    def __init__(self, batch, message):
        super().__init__(message)
        self.batch = batch


@dataclass(frozen=True)
class Snapshot:
    name: str
    path: Path | None
    size: int
    sha256: str


def windows_name_ok(name):
    if not name or name != name.strip() or name.endswith("."):
        return False
    if any(ord(char) < 32 or 127 <= ord(char) <= 159 or char in '<>:"/\\|?*' for char in name):
        return False
    stem = name.split(".", 1)[0].rstrip(" ")
    return not WINDOWS_RESERVED.fullmatch(stem)


def song_name_ok(name):
    try:
        return (windows_name_ok(name) and not name.startswith(".")
                and name.lower().endswith(".mp3") and len(name.encode("utf-8")) <= 240
                and not any('\u202a' <= char <= '\u202e' or '\u2066' <= char <= '\u2069' for char in name))
    except UnicodeEncodeError:
        return False


def file_metadata(path, expect):
    information = path.lstat()
    reparse = getattr(information, "st_file_attributes", 0) & NTFS_REPARSE_POINT
    if reparse or not expect(information.st_mode):
        raise WorkflowError(f"Percorso non regolare o con reparse point: {path}")
    return information


def source_directory(path):
    if (path.drive and not path.is_absolute()) or (os.name == "nt" and path.drive.startswith("\\")):
        raise WorkflowError("Indica una cartella su un'unità locale.")
    components = path.parts[1:] if path.anchor else path.parts
    if any(not windows_name_ok(part) for part in components):
        raise WorkflowError("Il percorso della cartella contiene componenti o stream non ammessi.")
    full_path = path.absolute()
    for folder in (*reversed(full_path.parents), full_path):
        file_metadata(folder, stat.S_ISDIR)
    return full_path


def inspect_files(folder, *, allow_empty=False):
    entries = {}
    used_names = set()
    for path in folder.iterdir():
        if not song_name_ok(path.name):
            raise WorkflowError(f"La cartella deve contenere solo MP3 con nomi Windows validi: {path.name!r}")
        name_key = unicodedata.normalize("NFC", path.name).casefold()
        if name_key in used_names:
            raise WorkflowError(f"Nome duplicato per Android: {path.name!r}")
        used_names.add(name_key)
        metadata = file_metadata(path, stat.S_ISREG)
        if not 0 < metadata.st_size <= MAX_BYTES:
            raise WorkflowError(f"Dimensione non ammessa: {path.name!r}")
        entries[path] = metadata
        if len(entries) > MAX_FILES:
            raise WorkflowError(f"La cartella supera il limite di {MAX_FILES} brani.")
    if not entries and not allow_empty:
        raise WorkflowError("La cartella è vuota.")
    if sum(info.st_size for info in entries.values()) > MAX_BYTES:
        raise WorkflowError("La cartella supera il limite complessivo di 512 MiB.")
    return dict(sorted(entries.items(), key=lambda entry: entry[0].name))


def same_file(first, second):
    return (first.st_dev, first.st_ino, first.st_size, first.st_mtime_ns) == (
        second.st_dev, second.st_ino, second.st_size, second.st_mtime_ns
    )


def check_streams(path):
    """Refuse a named data stream, including Zone.Identifier."""
    if os.name != "nt":
        return

    class StreamData(ctypes.Structure):
        _fields_ = [("size", ctypes.c_longlong), ("name", wintypes.WCHAR * 296)]

    api = ctypes.WinDLL("kernel32", use_last_error=True)
    api.FindFirstStreamW.argtypes = [wintypes.LPCWSTR, ctypes.c_int, ctypes.POINTER(StreamData), wintypes.DWORD]
    api.FindFirstStreamW.restype = wintypes.HANDLE
    api.FindNextStreamW.argtypes = [wintypes.HANDLE, ctypes.POINTER(StreamData)]
    api.FindNextStreamW.restype = wintypes.BOOL
    api.FindClose.argtypes = [wintypes.HANDLE]
    data = StreamData()
    handle = api.FindFirstStreamW(str(path), 0, ctypes.byref(data), 0)
    if handle == ctypes.c_void_p(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        if data.name != "::$DATA" or api.FindNextStreamW(handle, ctypes.byref(data)):
            raise WorkflowError(f"Stream NTFS alternativo rilevato: {path.name!r}")
        if ctypes.get_last_error() != 38:  # ERROR_HANDLE_EOF
            raise ctypes.WinError(ctypes.get_last_error())
    finally:
        api.FindClose(handle)


@contextmanager
def locked_reader(path):
    if os.name != "nt":
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as stream:
            yield stream
        return

    import msvcrt

    api = ctypes.WinDLL("kernel32", use_last_error=True)
    api.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
                                wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
    api.CreateFileW.restype = wintypes.HANDLE
    api.CloseHandle.argtypes = [wintypes.HANDLE]
    # Read-only sharing prevents another writer or rename. Open the entry itself so a
    # reparse point swapped into the path cannot redirect the file handle.
    handle = api.CreateFileW(str(path), 0x80000000, 1, None, 3, 0x00200000, None)
    if handle == ctypes.c_void_p(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        descriptor = msvcrt.open_osfhandle(handle, os.O_RDONLY | os.O_BINARY)
    except OSError:
        api.CloseHandle(handle)
        raise
    with os.fdopen(descriptor, "rb") as stream:
        yield stream


def take_snapshot(folder, destination, *, allow_empty=False):
    originals = inspect_files(folder, allow_empty=allow_empty)
    snapshots = []
    with ExitStack() as held:
        for index, (path, metadata) in enumerate(originals.items()):
            original = held.enter_context(locked_reader(path))
            now = os.fstat(original.fileno())
            if not stat.S_ISREG(now.st_mode) or not same_file(metadata, now):
                raise WorkflowError(f"File modificato mentre veniva aperto: {path.name!r}")
            file_metadata(path, stat.S_ISREG)
            check_streams(path)
            digest = hashlib.sha256()
            snapshot = destination / f"{index:03d}.mp3"
            remaining = metadata.st_size
            with snapshot.open("xb") as output:
                while remaining:
                    chunk = original.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        raise WorkflowError(f"File troncato durante la copia: {path.name!r}")
                    output.write(chunk)
                    digest.update(chunk)
                    remaining -= len(chunk)
            if original.read(1) or not same_file(metadata, os.fstat(original.fileno())):
                raise WorkflowError(f"File modificato durante la copia: {path.name!r}")
            snapshots.append(Snapshot(path.name, snapshot, metadata.st_size, digest.hexdigest()))
        current = inspect_files(source_directory(folder), allow_empty=allow_empty)
        if originals.keys() != current.keys() or any(not same_file(info, current[path]) for path, info in originals.items()):
            raise WorkflowError("I contenuti della cartella sono cambiati durante la copia.")
    return snapshots


def manifest_for(snapshots):
    manifest = json.dumps({
        "schema": 1,
        "files": [dict(name=item.name, size=item.size, sha256=item.sha256)
                  for item in sorted(snapshots, key=lambda item: item.name)],
    }, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(manifest).hexdigest()[:32], manifest


class ReceiptLedger:
    def __init__(self, path, serial):
        self.path = path
        self.pending_path = path.with_name(path.name + ".pending")
        self.scope = {"schema": 1, "app": PACKAGE, "serial": serial}
        self.confirmed = set()
        contents = self.read(path)
        if contents is not None:
            hashes = contents.get("confirmed")
            if not isinstance(hashes, list) or not all(is_sha256(digest) for digest in hashes):
                raise WorkflowError(f"Elenco SHA-256 non valido nella memoria degli invii: {path}")
            self.confirmed = set(hashes)

    def read(self, path):
        if not os.path.lexists(path):
            return None
        file_metadata(path, stat.S_ISREG)
        try:
            contents = json.loads(path.read_bytes(), object_pairs_hook=unique_json_object)
            if (not isinstance(contents, dict) or type(contents.get("schema")) is not int
                    or any(contents.get(key) != value for key, value in self.scope.items())):
                raise ValueError("scope mismatch")
            return contents
        except (ValueError, UnicodeError) as error:
            raise WorkflowError(f"Memoria degli invii non valida o associata a un altro telefono/app: {path}") from error

    def write(self, path, payload):
        path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(prefix=".evomusica-", suffix=".tmp", dir=path.parent, delete=False) as staging:
            temporary = Path(staging.name)
            try:
                staging.write(json.dumps({**self.scope, **payload}, ensure_ascii=False).encode("utf-8"))
                staging.flush()
                os.fsync(staging.fileno())
                staging.close()
                os.replace(temporary, path)
            finally:
                staging.close()
                temporary.unlink(missing_ok=True)

    def pending(self):
        contents = self.read(self.pending_path)
        if contents is None:
            return None
        manifest = contents.get("manifest")
        files = None
        if isinstance(manifest, dict) and type(manifest.get("schema")) is int and manifest["schema"] == 1:
            files = manifest.get("files")
        if not isinstance(files, list) or not 1 <= len(files) <= MAX_FILES:
            raise WorkflowError("Lotto in attesa non valido nella memoria degli invii.")
        items = []
        for entry in files:
            if not isinstance(entry, dict):
                raise WorkflowError("Voce non valida nel lotto in attesa.")
            name, size, digest = entry.get("name"), entry.get("size"), entry.get("sha256")
            if (not isinstance(name, str) or not song_name_ok(name) or type(size) is not int
                    or not 0 < size <= MAX_BYTES or not is_sha256(digest)):
                raise WorkflowError("Voce non valida nel lotto in attesa.")
            items.append(Snapshot(name, None, size, digest))
        batch, expected_manifest = manifest_for(items)
        unique_names = {unicodedata.normalize("NFC", item.name).casefold() for item in items}
        if (contents.get("batch") != batch or json.loads(expected_manifest) != manifest
                or len(unique_names) != len(items) or sum(item.size for item in items) > MAX_BYTES):
            raise WorkflowError("Il manifesto del lotto in attesa non corrisponde al suo identificatore.")
        return items, batch, expected_manifest

    def start(self, batch, manifest):
        self.write(self.pending_path, {"batch": batch, "manifest": json.loads(manifest)})

    def remaining(self, snapshots):
        known = set(self.confirmed)
        remaining = []
        for item in snapshots:
            if item.sha256 not in known:
                remaining.append(item)
                known.add(item.sha256)
        return remaining

    def confirm(self, items, imported):
        if type(imported) is not int or imported != len(items) or not items:
            raise WorkflowError("EvoMusica non ha confermato tutti i brani del lotto.")
        confirmed = self.confirmed | {item.sha256 for item in items}
        self.write(self.path, {"confirmed": sorted(confirmed)})
        self.confirmed = confirmed
        self.pending_path.unlink(missing_ok=True)


def unique_json_object(pairs):
    value = dict(pairs)
    if len(value) != len(pairs):
        raise ValueError("duplicate key")
    return value


def is_sha256(value):
    return isinstance(value, str) and re.fullmatch(r"[a-f0-9]{64}", value) is not None


def executable_path(value):
    # Avoid a cmd.exe/batch interpreter even if a same-named script is in PATH.
    program = shutil.which(os.fspath(value))
    if not program or (os.name == "nt" and Path(program).suffix.lower() != ".exe"):
        raise WorkflowError(f"Eseguibile non trovato: {value}")
    return Path(program).resolve(strict=True)


def run_process(command, *, timeout, env=None, data=None, stream=None):
    return subprocess.run(command, input=data, stdin=stream, capture_output=True,
                          timeout=timeout, env=env, check=False)


def scan_snapshot(scanner, database, snapshots):
    file_metadata(database, stat.S_ISDIR)
    for name in ("main", "daily"):
        archives = [candidate for suffix in ("cvd", "cld") if os.path.lexists(candidate := database / f"{name}.{suffix}")]
        if not archives or any(file_metadata(path, stat.S_ISREG).st_size == 0 for path in archives):
            raise WorkflowError(f"Database firme ClamAV mancante o vuoto: {name}")
    flags = [
        f"--database={database.resolve()}", f"--fail-if-cvd-older-than={MAX_DB_DAYS}", "--stdout",
        "--scan-archive=yes", "--heuristic-alerts=yes", "--alert-exceeds-max=yes", "--alert-encrypted=yes",
        "--follow-dir-symlinks=0", "--follow-file-symlinks=0", "--max-scantime=0",
        "--max-filesize=512M", "--max-scansize=1G", "--pcre-max-filesize=512M",
    ]
    result = run_process([scanner, *flags, *(item.path for item in snapshots)], timeout=SCAN_TIMEOUT)
    output = (result.stdout + b"\n" + result.stderr).decode("utf-8", errors="replace")
    if result.returncode == 1:
        raise WorkflowError("ClamAV ha rilevato una minaccia o una condizione di scansione bloccante. Invio annullato.")
    if not scan_completed(result.returncode, output, len(snapshots)):
        tail = "\n".join(output.strip().splitlines()[-7:])
        raise WorkflowError(f"Scansione ClamAV incompleta, firme scadute o errore dello scanner.\n{tail}")
    return output


def scan_completed(code, output, expected):
    def summary_field(field):
        return re.findall(rf"^{field}:\s*([0-9]+)\s*$", output, re.MULTILINE)

    signatures = summary_field("Known viruses")
    return (code == 0 and summary_field("Scanned files") == [str(expected)]
            and summary_field("Infected files") == ["0"] and len(signatures) == 1 and int(signatures[0]) > 0
            and not any(int(count) for count in summary_field("Total errors"))
            and not re.search(r"(?im)\b(?:error|warning)\s*[:\]]|\b(?:FOUND|ERROR)\s*$", output))


@contextmanager
def sender_lock(key):
    if os.name != "nt":
        raise WorkflowError("L'invio USB da questo programma è disponibile su Windows.")
    api = ctypes.WinDLL("kernel32", use_last_error=True)
    api.CreateMutexW.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
    api.CreateMutexW.restype = wintypes.HANDLE
    api.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    api.WaitForSingleObject.restype = wintypes.DWORD
    api.ReleaseMutex.argtypes = [wintypes.HANDLE]
    api.CloseHandle.argtypes = [wintypes.HANDLE]
    lock_name = hashlib.sha256(key.encode("utf-8")).hexdigest()[:24]
    handle = api.CreateMutexW(None, False, f"Local\\EvoMusica-USB-{lock_name}")
    if not handle:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        result = api.WaitForSingleObject(handle, 0)
        if result == 258:  # WAIT_TIMEOUT
            raise WorkflowError("Un altro invio EvoMusica è già in corso su questo telefono.")
        if result not in (0, 0x80):  # WAIT_OBJECT_0 / WAIT_ABANDONED
            raise ctypes.WinError(ctypes.get_last_error())
        try:
            yield
        finally:
            api.ReleaseMutex(handle)
    finally:
        api.CloseHandle(handle)


def run_as(command):
    return shlex.join(("run-as", PACKAGE, "sh", "-c", command))


class Receiver:
    def __init__(self, adb, serial, model):
        self.adb = adb
        self.env = os.environ.copy()
        for name in ("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT", "ANDROID_SERIAL"):
            self.env.pop(name, None)
        usb_serial = self.invoke(("-d", "get-serialno")).decode("utf-8").strip()
        if usb_serial != serial:
            raise WorkflowError("Il seriale indicato non corrisponde al telefono USB collegato.")
        rows = self.invoke(("devices", "-l")).decode("utf-8").splitlines()
        transport = [row for row in rows if row.split() and row.split()[0] == serial]
        if len(transport) != 1 or len(transport[0].split()) < 2 or transport[0].split()[1] != "device":
            raise WorkflowError("Il telefono USB non è autorizzato o non è disponibile in ADB.")
        match = re.search(r"\btransport_id:(\d+)\b", transport[0])
        if not match:
            raise WorkflowError("Non è stato possibile fissare il trasporto USB. Aggiorna Android Platform-Tools.")
        self.transport = ("-t", match[1])
        if self.device("get-serialno").decode("utf-8").strip() != serial:
            raise WorkflowError("Il trasporto USB è cambiato durante la verifica.")
        actual_model = self.device("shell", "getprop ro.product.model").decode("utf-8").strip()
        if actual_model != model:
            raise WorkflowError(f"Modello atteso {model!r}, rilevato {actual_model!r}. Nessun file inviato.")
        version_output = self.device("shell", f"dumpsys package {PACKAGE}").decode("utf-8", errors="replace")
        version = re.search(r"(?m)^\s*versionName=(\d+)\.(\d+)\.(\d+)(?:[-+]\S+)?\s*$", version_output)
        if version is None or tuple(map(int, version.groups())) < (0, 3, 0):
            raise WorkflowError("Sul telefono serve EvoMusica 0.3.0 o successivo, in versione debug.")
        uid = self.private("id -u").strip()
        if not uid.isdigit() or int(uid) < 10_000:
            raise WorkflowError("ADB non può accedere alla cartella privata della build debug di EvoMusica.")

    def invoke(self, args, *, timeout=ADB_TIMEOUT, data=None, stream=None):
        result = run_process((self.adb, *args), timeout=timeout, env=self.env, data=data, stream=stream)
        if result.returncode:
            details = (result.stdout + b"\n" + result.stderr).decode("utf-8", errors="replace").strip()[-1000:]
            raise AdbError(f"ADB non ha completato il comando ({result.returncode}): {details}")
        return result.stdout

    def device(self, *args, **kwargs):
        return self.invoke((*self.transport, *args), **kwargs)

    def private(self, command, **kwargs):
        return self.device("shell", run_as(command), **kwargs)

    def ready_exists(self, path):
        quoted = shlex.quote(path)
        result = self.private(f"if [ -f {quoted} ]; then printf ready; fi")
        if result not in (b"", b"ready"):
            raise WorkflowError("Risposta inattesa durante la verifica del lotto sul telefono.")
        return result == b"ready"

    def verify_file(self, path, size, digest):
        quoted = shlex.quote(path)
        response = self.private(f"set -e; n=$(wc -c < {quoted}); h=$(sha256sum < {quoted}); "
                                f"[ \"$n\" -eq {size} ] && [ \"${{h%% *}}\" = {digest} ] && printf verified",
                                timeout=UPLOAD_TIMEOUT)
        if response != b"verified":
            raise AdbError("Il telefono non ha confermato dimensione e SHA-256 del file trasferito.")

    def upload(self, path, size, digest, *, stream=None, data=None):
        temporary = path + ".part"
        quoted = shlex.quote(temporary)
        self.device("exec-in", run_as(f"umask 077; cat > {quoted}"), timeout=UPLOAD_TIMEOUT, stream=stream, data=data)
        # Raw exec-in can succeed on the host when the remote write failed. The shell
        # control channel confirms the exact bytes before publishing the name.
        self.verify_file(temporary, size, digest)
        if self.private(f"mv -f {quoted} {shlex.quote(path)} && printf published") != b"published":
            raise AdbError("Il telefono non ha confermato la pubblicazione del file trasferito.")

    def receipt(self, batch, expected):
        path = shlex.quote(f"{INBOX}/{batch}.result")
        output = self.private(f"if [ -f {path} ]; then head -c {REMOTE_RESULT_LIMIT + 1} {path}; fi")
        if not output:
            return None
        try:
            if len(output) > REMOTE_RESULT_LIMIT:
                raise ValueError("oversized receipt")
            result = json.loads(output)
            if not isinstance(result, dict) or result.get("batch") != batch:
                raise ValueError("batch mismatch")
            status, imported, message = result.get("status"), result.get("imported"), result.get("message")
            if status not in ("ok", "error") or type(imported) is not int:
                raise ValueError("invalid status or count")
            if (status == "ok" and imported != expected) or (status == "error" and imported != 0):
                raise ValueError("unexpected import count")
            if status == "error" and not isinstance(message, str):
                raise ValueError("invalid message")
        except (ValueError, UnicodeError) as error:
            raise WorkflowError("Ricevuta Android non valida.") from error
        if status == "error":
            raise ImportRejected(f"EvoMusica ha rifiutato il lotto {batch}: {message!r}")
        return imported

    def send(self, snapshots, streams, batch, manifest, wait_seconds):
        expected = len(snapshots)
        receipt = self.receipt(batch, expected)
        if receipt is not None:
            return receipt
        batch_dir = f"{INBOX}/{batch}"
        ready = f"{batch_dir}/ready.json"
        digest = hashlib.sha256(manifest).hexdigest()
        if not self.ready_exists(ready):
            # A previous app run may have completed the batch between both reads.
            receipt = self.receipt(batch, expected)
            if receipt is not None:
                return receipt
            self.private(f"umask 077; mkdir -p {shlex.quote(batch_dir)}")
            for snapshot, stream in zip(snapshots, streams, strict=True):
                self.upload(f"{batch_dir}/{snapshot.name}", snapshot.size, snapshot.sha256, stream=stream)
            self.upload(ready, len(manifest), digest, data=manifest)
        return self.confirm_ready(batch, expected, manifest, wait_seconds)

    def confirm_ready(self, batch, expected, manifest, wait_seconds):
        ready = f"{INBOX}/{batch}/ready.json"
        try:
            self.verify_file(ready, len(manifest), hashlib.sha256(manifest).hexdigest())
        except AdbError:
            receipt = self.receipt(batch, expected)
            if receipt is not None:
                return receipt
            raise

        try:
            launch = self.device("shell", f"am start --activity-single-top -n {PACKAGE}/.MainActivity")
            if b"Error:" in launch or b"Exception" in launch:
                raise DeliveryPending(batch, "Apri EvoMusica sul telefono per completare l'importazione.")
            deadline = time.monotonic() + wait_seconds
            while True:
                receipt = self.receipt(batch, expected)
                if receipt is not None:
                    return receipt
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise DeliveryPending(batch, "Sblocca il telefono e apri EvoMusica per completare l'importazione.")
                time.sleep(min(1, remaining))
        except (AdbError, OSError, subprocess.TimeoutExpired) as error:
            raise DeliveryPending(batch, "Connessione interrotta dopo la pubblicazione. Riapri EvoMusica e riprova.") from error


def scanned_batch(args, snapshots):
    batch, manifest = manifest_for(snapshots)
    scan_snapshot(executable_path(args.clamscan), args.database, snapshots)
    print(f"ClamAV ha completato la scansione senza rilevamenti su {len(snapshots)} MP3. Lotto {batch}.", flush=True)
    return batch, manifest


def receive_pending(args, receiver, pending, frozen):
    items, batch, manifest = pending
    imported = receiver.receipt(batch, len(items))
    if imported is not None:
        return imported
    if receiver.ready_exists(f"{INBOX}/{batch}/ready.json"):
        return receiver.confirm_ready(batch, len(items), manifest, args.wait_seconds)

    available = {(item.name, item.size, item.sha256): item for item in frozen}
    try:
        originals = [available[item.name, item.size, item.sha256] for item in items]
    except KeyError as error:
        # If Android promoted the batch while checking it, recover the original receipt.
        imported = receiver.receipt(batch, len(items))
        if imported is not None:
            return imported
        raise WorkflowError(f"Il lotto {batch} è ancora in attesa. Per riprenderlo rimetti nella cartella gli MP3 originali.") from error
    scanned_batch(args, originals)
    return receiver.send(originals, [frozen[item] for item in originals], batch, manifest, args.wait_seconds)


def send_remembered(args, path, frozen):
    ledger = ReceiptLedger(path, args.serial)
    pending = ledger.pending()
    snapshots = list(frozen)
    new = ledger.remaining(snapshots)
    if pending is None and not new:
        print("Nessun nuovo MP3 da inviare.")
        return

    receiver = Receiver(executable_path(args.adb), args.serial, args.model)
    try:
        if pending is not None:
            items, batch, _ = pending
            imported = receive_pending(args, receiver, pending, frozen)
            ledger.confirm(items, imported)
            print(f"EvoMusica ha confermato il lotto in attesa {batch}. Brani confermati: {imported}.")
            new = ledger.remaining(snapshots)
        if new:
            batch, manifest = scanned_batch(args, new)
            ledger.start(batch, manifest)
            imported = receiver.send(new, [frozen[item] for item in new], batch, manifest, args.wait_seconds)
            ledger.confirm(new, imported)
            print(f"EvoMusica ha confermato il lotto {batch}. Brani confermati: {imported}.")
    except ImportRejected:
        ledger.pending_path.unlink(missing_ok=True)
        raise


def cli(argv=None):
    parser = argparse.ArgumentParser(description="Scansiona e invia a EvoMusica una cartella dedicata con soli MP3.")
    parser.add_argument("folder", type=Path, help="cartella locale con gli MP3 direttamente al suo interno")
    parser.add_argument("--serial", help="seriale ADB del telefono collegato via USB")
    parser.add_argument("--model", default=DEFAULT_MODEL, help=f"valore esatto di ro.product.model (predefinito: {DEFAULT_MODEL})")
    parser.add_argument("--adb", default="adb.exe" if os.name == "nt" else "adb", help="percorso di adb.exe se non è in PATH")
    parser.add_argument("--clamscan", default=DEFAULT_CLAMSCAN, help="percorso di clamscan.exe")
    parser.add_argument("--database", default=DEFAULT_DATABASE, type=Path, help="cartella locale delle firme ClamAV")
    parser.add_argument("--wait-seconds", type=int, default=30, help="secondi di attesa della ricevuta (predefinito: 30)")
    parser.add_argument("--scan-only", action="store_true", help="verifica i file con ClamAV senza collegarsi ad ADB")
    parser.add_argument("--remember", type=Path, help="file delle ricevute per evitare di inviare di nuovo gli stessi MP3")
    args = parser.parse_args(argv)
    if not args.scan_only and (not args.serial or not re.fullmatch(r"[A-Za-z0-9._-]{1,128}", args.serial)
                               or args.serial.startswith("emulator-")):
        parser.error("--serial deve indicare un seriale ADB USB esplicito, non un emulatore")
    if not 0 <= args.wait_seconds <= 600:
        parser.error("--wait-seconds deve essere tra 0 e 600")
    if not args.model.strip():
        parser.error("--model deve indicare un modello di telefono")
    if os.name == "nt" and sys.version_info < (3, 13):
        parser.error("su Windows serve Python 3.13 o successivo per creare una cartella temporanea privata")
    return args


def main(argv=None):
    args = cli(argv)
    try:
        source = source_directory(args.folder)
        remember = None if args.scan_only or args.remember is None else Path(os.path.abspath(args.remember))
        if remember is not None:
            real_path = remember.resolve()
            if not windows_name_ok(remember.name) or source in real_path.parents or source == real_path:
                raise WorkflowError("Salva la memoria degli invii in un file esterno alla cartella degli MP3.")
        with tempfile.TemporaryDirectory(prefix="EvoMusica-USB-") as temporary, ExitStack() as held:
            snapshots = take_snapshot(source, Path(temporary), allow_empty=remember is not None)
            frozen = {item: held.enter_context(locked_reader(item.path)) for item in snapshots}
            if remember is not None:
                with sender_lock(args.serial), sender_lock(f"ledger:{os.path.normcase(real_path)}"):
                    send_remembered(args, remember, frozen)
                return 0
            batch, manifest = scanned_batch(args, snapshots)
            if args.scan_only:
                return 0
            with sender_lock(args.serial):
                receiver = Receiver(executable_path(args.adb), args.serial, args.model)
                imported = receiver.send(snapshots, frozen.values(), batch, manifest, args.wait_seconds)
                print(f"EvoMusica ha confermato il lotto {batch}. Brani confermati: {imported}.")
        return 0
    except DeliveryPending as pending:
        print(f"Lotto {pending.batch} in attesa di ricevuta. {pending}", file=sys.stderr)
        return 3
    except (WorkflowError, OSError, subprocess.TimeoutExpired, UnicodeError) as error:
        print(f"Operazione interrotta. {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
