# Streaming 64-bit NX2AOBB1 packer and verifier (matches nxnative/dm/android/obb_android.c byte-for-byte).
#
# Header (32 bytes, little-endian):
#   0..8   magic = b"NX2AOBB1"
#   8..12  format_version = 1 (u32)
#   12..16 file_count (u32)
#   16..24 total_payload_bytes (u64)
#   24..28 version_code (u32)
#   28..32 reserved = 0 (u32)
#
# Per file entry (sorted by UTF-8 POSIX relative path):
#   0..2   path_len (u16)
#   2..4   flags = 0 (u16)
#   4..8   crc32 (u32, zlib.crc32 & 0xffffffff)
#   8..16  file_size (u64)
#   16..   path bytes (UTF-8, no NUL, no leading /, no .., no backslash, 0 < path_len < 512)
#   ...    raw file payload
import os, struct, zlib
from pathlib import Path

from porter.upstream import BuildError

MAGIC = b'NX2AOBB1'
FORMAT_VER = 1
HDR = struct.Struct('<8sIIQII')
ENT = struct.Struct('<HHIQ')
CHUNK = 4 << 20


def obb_name(package, version_code):
    return f'main.{int(version_code)}.{package}.obb'


def _safe_rel(rel):
    if not rel or rel.startswith('/') or '\\' in rel:
        return False
    parts = rel.split('/')
    return all(p not in ('', '.', '..') for p in parts)


def pack(data_dir, out_dir, package, version_code, progress=None):
    """Stream all files in data_dir into <out_dir>/main.<version_code>.<package>.obb. Returns Path."""
    data_dir = Path(data_dir).resolve()
    out_dir = Path(out_dir).resolve()
    if not data_dir.is_dir():
        raise BuildError(f'OBB source folder does not exist: {data_dir}')
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / obb_name(package, version_code)
    tmp_path = out_path.with_name(out_path.name + '.partial')

    entries = []
    total_bytes = 0
    for root, _, names in os.walk(data_dir):
        for name in names:
            fp = Path(root) / name
            if not fp.is_file():
                continue
            rel = fp.relative_to(data_dir).as_posix()
            if not _safe_rel(rel):
                raise BuildError(f'unsafe relative path for OBB: {rel!r}')
            rel_b = rel.encode('utf-8')
            if not rel_b or len(rel_b) >= 512:
                raise BuildError(f'OBB entry path length out of range ({len(rel_b)}): {rel}')
            sz = fp.stat().st_size
            entries.append((rel_b, fp, sz))
            total_bytes += sz
    entries.sort(key=lambda e: e[0])

    done_bytes = 0
    try:
        with tmp_path.open('w+b') as out:
            out.write(HDR.pack(MAGIC, FORMAT_VER, len(entries), total_bytes, int(version_code), 0))
            for i, (rel_b, fp, fsz) in enumerate(entries):
                eh_pos = out.tell()
                out.write(ENT.pack(len(rel_b), 0, 0, fsz))
                out.write(rel_b)
                crc = 0
                written = 0
                with fp.open('rb') as src:
                    while True:
                        buf = src.read(CHUNK)
                        if not buf:
                            break
                        crc = zlib.crc32(buf, crc)
                        out.write(buf)
                        written += len(buf)
                        done_bytes += len(buf)
                        if progress and (done_bytes == total_bytes or written % (16 << 20) == 0):
                            progress(done_bytes, total_bytes, f'{i + 1:,}/{len(entries):,} files')
                if written != fsz:
                    raise BuildError(f'file changed size while packing OBB: {fp} ({written} != {fsz})')
                end_pos = out.tell()
                out.seek(eh_pos + 4)
                out.write(struct.pack('<I', crc & 0xFFFFFFFF))
                out.seek(end_pos)
            if progress:
                progress(total_bytes, total_bytes, f'{len(entries):,} files')
        os.replace(tmp_path, out_path)
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        raise
    return out_path


def verify(obb_path):
    """Validate an NX2AOBB1 archive's header, entry paths, sizes, and CRC32 checksums. Returns summary dict."""
    obb_path = Path(obb_path)
    file_size = obb_path.stat().st_size
    with obb_path.open('rb') as f:
        hdr = f.read(HDR.size)
        if len(hdr) != HDR.size:
            raise BuildError(f'{obb_path.name}: truncated OBB header')
        magic, fmt_ver, count, total_bytes, ver_code, _ = HDR.unpack(hdr)
        if magic != MAGIC:
            raise BuildError(f'{obb_path.name}: invalid OBB magic {magic!r}')
        if fmt_ver != FORMAT_VER:
            raise BuildError(f'{obb_path.name}: unsupported OBB format version {fmt_ver}')
        seen = 0
        paths = []
        for i in range(count):
            eh = f.read(ENT.size)
            if len(eh) != ENT.size:
                raise BuildError(f'{obb_path.name}: truncated entry header {i}')
            plen, _flags, want_crc, fsz = ENT.unpack(eh)
            if not plen or plen >= 512:
                raise BuildError(f'{obb_path.name}: invalid path length {plen} at entry {i}')
            raw_rel = f.read(plen)
            if len(raw_rel) != plen:
                raise BuildError(f'{obb_path.name}: truncated entry path {i}')
            rel = raw_rel.decode('utf-8')
            if not _safe_rel(rel):
                raise BuildError(f'{obb_path.name}: unsafe entry path {rel!r}')
            crc = 0
            left = fsz
            while left > 0:
                buf = f.read(min(CHUNK, left))
                if not buf:
                    raise BuildError(f'{obb_path.name}: truncated payload for {rel}')
                crc = zlib.crc32(buf, crc)
                left -= len(buf)
            if (crc & 0xFFFFFFFF) != want_crc:
                raise BuildError(f'{obb_path.name}: CRC32 mismatch on {rel} ({crc & 0xffffffff:#010x} != {want_crc:#010x})')
            seen += fsz
            paths.append(rel)
        if f.tell() != file_size:
            raise BuildError(f'{obb_path.name}: trailing bytes after entry table ({f.tell()} != {file_size})')
        if seen != total_bytes:
            raise BuildError(f'{obb_path.name}: payload total mismatch ({seen} != {total_bytes})')
    return dict(format_version=fmt_ver, files=count, bytes=total_bytes, version_code=ver_code, paths=paths)
