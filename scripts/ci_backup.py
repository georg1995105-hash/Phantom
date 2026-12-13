"""Public synthetic fixture only. Verify each authenticated entry independently of Android."""
import hashlib
import io
import json
import secrets
import time
import zipfile

# Per-run password on a disposable emulator, never written to evidence.
_PASSWORD = secrets.token_hex(12)


def enter_password(adb, wait, create):
    wait("Защита резервной копии" if create else "Открыть резервную копию")
    adb("shell", "input", "text", _PASSWORD)
    if create:
        adb("shell", "input", "keyevent", "KEYCODE_TAB")
        time.sleep(.25)
        adb("shell", "input", "text", _PASSWORD)
    time.sleep(.25)
    adb("shell", "input", "keyevent", "KEYCODE_ENTER")


def read_zip(data, encrypted):
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        assert sum(entry.file_size for entry in archive.infolist()) <= 2 * 1024 * 1024
        assert archive.testzip() is None, "Public backup failed ZIP CRC verification"
        extension = ".p1" if encrypted else ".json"
        first = "manifest" + extension
        header = archive.read(first)
        if encrypted:
            from cryptography.hazmat.primitives.ciphers.aead import AESGCM
            key = hashlib.pbkdf2_hmac("sha256", _PASSWORD.encode(), header[:16], 600_000, 32)
            aes = AESGCM(key)
            header = header[16:]

        def parse(index, raw):
            if encrypted:
                raw = aes.decrypt(index.to_bytes(12, "big"), raw, b"phantom-backup-p1")
            return json.loads(raw)

        manifest = parse(0, header)
        assert (manifest["format"], manifest["version"], manifest["backupVersion"]) == (
            "phantom-backup-archive", 1, 2)
        count = manifest["count"]
        assert isinstance(count, int) and 0 < count <= 20_000
        entries = [first] + [f"subscriptions/{index}{extension}" for index in range(count)]
        assert archive.namelist() == entries, "Public backup has missing or unexpected records"
        return manifest, [parse(i, archive.read(name)) for i, name in enumerate(entries[1:], 1)]
