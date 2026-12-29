"""Pure bounded container/transfer policy for standalone personal Beta only.

No credentials, infrastructure configuration, or release authority.
"""
from pathlib import Path
import math
import os
import re
import shutil
import stat
import struct
import zipfile

APK_MAX = 2_000_000_000
LEGACY_APK_MAX = 262_144_000 - 1
ENVELOPE_OVERHEAD = len(b"PHANTOM-OTA\x01") + 512 + 12 + 16
ENVELOPE_MAX = APK_MAX + ENVELOPE_OVERHEAD
ZIP_MAX = 2_020_000_000
ZIP_CD_MAX = 64 * 1024
COPY_CHUNK = 1024 * 1024
DISK_RESERVE = 512 * 1024 * 1024
MIN_BYTES_PER_SECOND = 1024 * 1024
TYPED_DEADLINE = 7200


def require(ok, message):
    if not ok:
        raise ValueError(message)


def apk_size_ok(size):
    return type(size) is int and 1025 <= size <= APK_MAX


def artifact_size_ok(size):
    return type(size) is int and 1_000_000 < size <= ZIP_MAX


def require_space(path, required, free=None):
    require(type(required) is int and required >= 0, "Invalid disk budget")
    if free is None:
        free = shutil.disk_usage(path).free
    require(type(free) is int and free >= required + DISK_RESERVE,
            "Insufficient disk space for verified Beta transaction and reserve")


def seconds_for(size, passed=1, base=180, floor=300):
    require(type(size) is int and 0 <= size <= ZIP_MAX and type(passed) is int and 1 <= passed <= 2,
            "Invalid transfer deadline input")
    return max(floor, base + math.ceil(size * passed / MIN_BYTES_PER_SECOND))


def bounded_chunk(offset, count, size):
    require(type(offset) is int and type(count) is int and type(size) is int
            and 0 <= offset <= size <= ZIP_MAX and 0 <= count <= size - offset,
            "Transfer exceeded the declared bound")
    return offset + count


def _read_at(f, offset, count, total):
    require(0 <= offset <= total and 0 <= count <= total - offset, "Invalid ZIP directory offset")
    f.seek(offset)
    data = f.read(count)
    require(len(data) == count, "Truncated ZIP directory")
    return data


def check_directory(path, *, expected_entries=2, max_cd=ZIP_CD_MAX, max_size=ZIP_MAX):
    """Bound ZIP central-directory memory before ZipFile opens it. Allow bounded ZIP64."""
    total = path.stat().st_size
    require(22 <= total <= max_size, "Invalid ZIP size")
    with path.open("rb") as f:
        start = max(0, total - 65557)
        tail = _read_at(f, start, total-start, total)
        pos = tail.rfind(b"PK\x05\x06")
        require(pos >= 0 and pos + 22 <= len(tail), "Missing ZIP end record")
        disk, cd_disk, nd, n, cd_size, cd_offset, comment = struct.unpack_from("<HHHHIIH",tail,pos+4)
        end = start+pos
        require(pos+22+comment == len(tail) and disk == cd_disk == 0, "Invalid multi-disk ZIP")
        sentinel = n == 0xffff or nd == 0xffff or cd_size == 0xffffffff or cd_offset == 0xffffffff
        has_locator = end >= 20 and _read_at(f,end-20,4,total) == b"PK\x06\x07"
        if sentinel or has_locator:
            legacy=(nd,n,cd_size,cd_offset)
            locator = _read_at(f,end-20,20,total)
            require(locator[:4] == b"PK\x06\x07", "Missing ZIP64 locator")
            ld, zoff, disks = struct.unpack_from("<IQI",locator,4)
            require(ld == 0 and disks == 1, "Invalid ZIP64 disks")
            record = _read_at(f,zoff,56,total)
            require(record[:4]==b"PK\x06\x06","Invalid ZIP64 record")
            rec_size=struct.unpack_from("<Q",record,4)[0]
            require(44<=rec_size<=1024 and zoff+12+rec_size==end-20,"Invalid ZIP64 record size")
            _,_,zd,zcd,nd,n,cd_size,cd_offset=struct.unpack_from("<HHIIQQQQ",record,12)
            require(zd==zcd==0,"Invalid ZIP64 disks")
            require(all(old==new or old==marker for old,new,marker in zip(legacy,(nd,n,cd_size,cd_offset),(0xffff,0xffff,0xffffffff,0xffffffff))),"Conflicting ZIP64 directory metadata")
            end=zoff
        require(nd==n and (n==expected_entries if expected_entries is not None else 0<n<=100000),
                "Unexpected ZIP entry count")
        require(0<cd_size<=max_cd and cd_offset+cd_size==end and cd_offset<end,
                "Unexpected ZIP directory size or layout")
    return n


def exact_envelope_zip(path, target, source_sha, *, envelope_max=ENVELOPE_MAX):
    """Validate metadata before extraction; bounded copy to a newly-created file only."""
    require(1 <= envelope_max <= ENVELOPE_MAX and re.fullmatch(r"[0-9a-f]{40}",source_sha) is not None,"Invalid envelope policy")
    check_directory(path)
    with zipfile.ZipFile(path) as bundle:
        members=bundle.infolist()
        require(sorted(x.filename for x in members)==["Phantom.apk.enc","source-commit.txt"],"Unexpected encrypted assets")
        items={x.filename:x for x in members}
        for info in members:
            mode=(info.external_attr>>16)&0o170000
            require(mode in (0,stat.S_IFREG) and not info.is_dir() and not info.flag_bits&1 and
                    0<=info.compress_size<=path.stat().st_size and
                    info.compress_type in (zipfile.ZIP_STORED,zipfile.ZIP_DEFLATED),
                    "Unexpected ZIP entry type")
        txt=items["source-commit.txt"]
        enc=items["Phantom.apk.enc"]
        require(40<=txt.file_size<=128 and 0<enc.file_size<=envelope_max,
                "Unexpected uncompressed entry size")
        with bundle.open(txt) as f:
            actual=f.read(129)
        require(len(actual)==txt.file_size and actual.decode("ascii").strip()==source_sha,"Source binding")
        # Existing archive occupies disk already. Reserve both the encrypted
        # member and decrypted output plus protected filesystem headroom.
        require_space(target.parent, 2*enc.file_size)
        fd=os.open(target,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
        with os.fdopen(fd,"wb") as dst,bundle.open(enc) as src:
            remaining=enc.file_size
            while remaining:
                part=src.read(min(COPY_CHUNK,remaining))
                require(part,"Truncated encrypted member")
                dst.write(part);remaining-=len(part)
            require(not src.read(1),"Unexpected encrypted member length")
    return target


def check_apk_directory(path):
    # The output is a signed legitimate APK, but bound its central directory
    # before ZipFile.testzip and the ELF auditor allocate entry records.
    require(apk_size_ok(path.stat().st_size),"Unexpected Beta APK length")
    check_directory(path,expected_entries=None,max_cd=32*1024*1024,max_size=APK_MAX)
    with zipfile.ZipFile(path) as bundle:
        names=bundle.namelist()
        require(len(names)<=100000 and len(set(names))==len(names),"APK entry count or duplicate names")
        expanded=0
        for entry in bundle.infolist():
            require(0<=entry.file_size<=APK_MAX and 0<=entry.compress_size<=APK_MAX,
                    "Unexpected APK entry length")
            expanded+=entry.file_size
            require(expanded<=8*APK_MAX,"Unexpected APK expanded size")
