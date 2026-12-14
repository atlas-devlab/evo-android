# SPDX-License-Identifier: AGPL-3.0-only
import hashlib
import io
import json
import os
from pathlib import Path
import shlex
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import send_checked_music as sender


class StubReceiver(sender.Receiver):
    def __init__(self):
        self.calls = []
        self.payload = None
        self.checked = True

    def device(self, mode, command, **options):
        wrapper = shlex.split(command)
        if wrapper[:4] != ["run-as", sender.PACKAGE, "sh", "-c"] or len(wrapper) != 5:
            raise AssertionError(f"Invalid Android shell wrapper: {wrapper!r}")
        body = wrapper[-1]
        self.calls.append((mode, body))
        if mode == "exec-in":
            stream = options.get("stream")
            self.payload = stream.read() if stream is not None else options.get("data")
            return b""  # Raw exec-in supplies no remote success token.
        if body.endswith("printf verified"):
            return b"verified" if self.checked else b""
        if body.endswith("printf published"):
            return b"published"
        raise AssertionError(f"Unexpected command: {body!r}")


class SenderTest(unittest.TestCase):
    def test_binary_upload_and_quoting(self):
        receiver = StubReceiver()
        name = "files/usb-inbox/caffè d'Ora $(echo nope); 01.MP3"
        binary = b"ID3\x00\r\n\xff\x1a\x00"
        digest = hashlib.sha256(binary).hexdigest()
        receiver.upload(name, len(binary), digest, stream=io.BytesIO(binary))
        self.assertEqual(receiver.payload, binary)
        self.assertEqual([mode for mode, _ in receiver.calls], ["exec-in", "shell", "shell"])
        self.assertEqual(shlex.split(receiver.calls[0][1]), ["umask", "077;", "cat", ">", name + ".part"])
        self.assertIn(digest, receiver.calls[1][1])
        move = shlex.split(receiver.calls[2][1])
        self.assertEqual(move[:4], ["mv", "-f", name + ".part", name])

    def test_raw_upload_is_not_enough_to_publish(self):
        receiver = StubReceiver()
        receiver.checked = False
        with self.assertRaises(sender.AdbError):
            receiver.upload("a.mp3", 3, hashlib.sha256(b"ID3").hexdigest(), data=b"ID3")
        self.assertEqual(len(receiver.calls), 2)

    def test_subprocess_keeps_binary_stdin(self):
        audio = b"ID3\x00\r\n\xff\x1a\x00"
        child = (sys.executable, "-c", "import sys; sys.stdout.buffer.write(sys.stdin.buffer.read())")
        with tempfile.TemporaryFile() as stream:
            stream.write(audio)
            stream.seek(0)
            result = sender.run_process(child, timeout=5, stream=stream)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stdout, audio)

    def test_manifest_stable_and_utf8(self):
        a = sender.Snapshot("a.MP3", Path("0.mp3"), 2, "a" * 64)
        b = sender.Snapshot("è.mp3", Path("1.mp3"), 3, "b" * 64)
        batch, manifest = sender.manifest_for([b, a])
        self.assertEqual(sender.manifest_for([a, b]), (batch, manifest))
        self.assertRegex(batch, r"^[a-f0-9]{32}$")
        self.assertEqual([entry["name"] for entry in json.loads(manifest)["files"]], ["a.MP3", "è.mp3"])

    def test_only_complete_scans_pass(self):
        result = "Known viruses: 100\r\nScanned files: 2\r\nInfected files: 0\r\n"
        self.assertTrue(sender.scan_completed(0, result, 2))
        self.assertFalse(sender.scan_completed(0, result, 3))
        self.assertFalse(sender.scan_completed(2, result, 2))
        self.assertFalse(sender.scan_completed(0, result + "Total errors: 1\n", 2))
        self.assertFalse(sender.scan_completed(0, result + "WARNING: Stale database\n", 2))

    def test_receipt_requires_a_complete_import(self):
        receiver = sender.Receiver.__new__(sender.Receiver)
        batch = "0" * 32
        with patch.object(receiver, "private", return_value=json.dumps({
            "batch": batch, "status": "ok", "imported": 3,
        }).encode("utf-8")):
            self.assertEqual(receiver.receipt(batch, 3), 3)
            with self.assertRaises(sender.WorkflowError):
                receiver.receipt(batch, 4)

    def test_ledger_skips_same_bytes_and_accepts_changed_bytes(self):
        with tempfile.TemporaryDirectory() as work:
            state = Path(work) / "state.json"
            original = sender.Snapshot("a.mp3", Path("0.mp3"), 2, "a" * 64)
            renamed = sender.Snapshot("b.mp3", Path("1.mp3"), 2, "a" * 64)
            changed = sender.Snapshot("a.mp3", Path("2.mp3"), 2, "b" * 64)
            ledger = sender.ReceiptLedger(state, "serial")
            self.assertEqual(ledger.remaining([original, renamed]), [original])
            ledger.start(*sender.manifest_for([original]))
            self.assertFalse(state.exists())
            with self.assertRaises(sender.WorkflowError):
                ledger.confirm([original], 0)
            self.assertFalse(state.exists())
            ledger.confirm([original], 1)
            self.assertFalse(ledger.pending_path.exists())
            self.assertEqual(sender.ReceiptLedger(state, "serial").remaining([renamed, changed]), [changed])
            with self.assertRaises(sender.WorkflowError):
                sender.ReceiptLedger(state, "other-serial")

    def test_ledger_rejects_bad_json_and_invalid_hash(self):
        with tempfile.TemporaryDirectory() as work:
            state = Path(work) / "state.json"
            state.write_text("{broken", encoding="utf-8")
            with self.assertRaises(sender.WorkflowError):
                sender.ReceiptLedger(state, "serial")
            state.write_text(json.dumps({
                "schema": 1, "app": sender.PACKAGE, "serial": "serial", "confirmed": ["not a SHA-256"],
            }), encoding="utf-8")
            with self.assertRaises(sender.WorkflowError):
                sender.ReceiptLedger(state, "serial")

    def test_pending_retry_uses_the_original_manifest(self):
        with tempfile.TemporaryDirectory() as work:
            args = SimpleNamespace(wait_seconds=0)
            old = sender.Snapshot("a.mp3", Path("0.mp3"), 2, "a" * 64)
            new = sender.Snapshot("b.mp3", Path("1.mp3"), 2, "b" * 64)
            batch, manifest = sender.manifest_for([old])
            ledger = sender.ReceiptLedger(Path(work) / "state.json", "serial")
            ledger.start(batch, manifest)
            pending = ledger.pending()
            self.assertEqual(pending[1:], (batch, manifest))
            frozen = {old: io.BytesIO(), new: io.BytesIO()}
            receiver = StubReceiver()
            with patch.object(receiver, "receipt", return_value=None), patch.object(receiver, "ready_exists", return_value=False), \
                    patch.object(sender, "scanned_batch") as scan, patch.object(receiver, "send", return_value=1) as send:
                self.assertEqual(sender.receive_pending(args, receiver, pending, frozen), 1)
                scan.assert_called_once_with(args, [old])
                send.assert_called_once_with([old], [frozen[old]], batch, manifest, 0)

    def test_filename_and_top_level_constraints(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            self.assertFalse(sender.song_name_ok("COm¹.mp3"))
            self.assertFalse(sender.song_name_ok("brano.mp3:alt"))
            self.assertFalse(sender.song_name_ok("brano\u202e.mp3"))
            self.assertTrue(sender.song_name_ok("04. L'estate – live.MP3"))
            (folder / "brano.mp3").write_bytes(b"mock audio")
            (folder / "annidato.mp3").mkdir()
            with self.assertRaises(sender.WorkflowError):
                sender.inspect_files(folder)

    @unittest.skipUnless(os.name == "nt", "NTFS alternate streams require Windows")
    def test_ntfs_alternate_stream_rejected(self):
        with tempfile.TemporaryDirectory() as work:
            song = Path(work) / "brano.mp3"
            song.write_bytes(b"mock audio")
            sender.check_streams(song)
            with open(f"{song}:verifica", "wb") as stream:
                stream.write(b"synthetic metadata")
            with self.assertRaises(sender.WorkflowError):
                sender.check_streams(song)


if __name__ == "__main__":
    unittest.main()
