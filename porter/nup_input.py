# Read-only NUP v1 container reader and extractor (format 1.0-draft, no prod.keys needed).
# Supports standalone merged updates (exefs + romfs in one update package), base + update overlays, and addon (DLC) packages.
import hashlib, os, shutil, struct
from pathlib import Path

from porter import dumps
from porter.upstream import BuildError, nsp

MAGIC, TOC_MAGIC = b'NUP\x01', b'TOC\x01'
SB = struct.Struct('<4sHHQQ32sQQII16s32s')   # superblock, 0x80 bytes
TOC = struct.Struct('<4sIQQQQQ')             # TOC header, 0x30 bytes
PKG = struct.Struct('<QIIIIBBHIQI20s')       # package record, 0x40 bytes
DIR = struct.Struct('<IIIIQ')                # directory record, 0x18 bytes
FILE = struct.Struct('<IIQQQ32sBBH12s')      # file record, 0x50 bytes
NONE = 0xFFFFFFFF
BASE, UPDATE, ADDON = 0, 1, 2
RAW, ZSTD = 0, 1
CHUNK = 4 << 20


def is_nup(path):
    p = Path(path)
    if not p.is_file() or p.suffix.lower() != '.nup':
        return False
    try:
        with p.open('rb') as f:
            return f.read(4) == MAGIC
    except OSError:
        return False


def find_single_nup(folder):
    """If folder has no NSP/XCI/NSZ/XCZ files and exactly one .nup file, return it; else None."""
    p = Path(folder)
    if p.is_file():
        return p if is_nup(p) else None
    if not p.is_dir():
        return None
    dumps_found = [f for f in p.iterdir() if f.is_file() and f.suffix.lower()[1:] in dumps.EXTS]
    if dumps_found:
        return None
    nups = [f for f in p.iterdir() if f.is_file() and f.suffix.lower() == '.nup']
    if len(nups) == 1 and is_nup(nups[0]):
        return nups[0]
    return None


class _Pkg:
    def __init__(self, index, title_id, root, exefs, romfs, version, kind, flags):
        self.index = index
        self.title_id = title_id
        self.root = root
        self.exefs = exefs
        self.romfs = romfs
        self.version = version
        self.kind = kind
        self.flags = flags

    @property
    def standalone(self):
        return (self.flags & 1) != 0


class _SliceReader:
    """Bounded read-only file slice view for streaming zstd decompression."""
    def __init__(self, f, start, length):
        self._f = f
        self._pos = start
        self._end = start + length

    def read(self, n=-1):
        left = self._end - self._pos
        if left <= 0:
            return b''
        want = left if n is None or n < 0 else min(n, left)
        self._f.seek(self._pos)
        data = self._f.read(want)
        self._pos += len(data)
        return data

    def readable(self):
        return True


class NupReader:
    def __init__(self, path):
        self.path = Path(path).expanduser().resolve()
        self._f = self.path.open('rb')
        try:
            st = os.fstat(self._f.fileno())
            self.size = st.st_size
            head = self._f.read(SB.size)
            if len(head) < SB.size:
                raise BuildError(f'{self.path.name}: not a NUP file (shorter than superblock)')
            magic, hsize, _hver, toc_off, toc_size, toc_sha, blob, fsize, npk, flags, _uuid, _ = SB.unpack(head)
            if magic != MAGIC:
                raise BuildError(f'{self.path.name}: unsupported or invalid NUP magic {magic!r}')
            if hsize < SB.size or flags:
                raise BuildError(f'{self.path.name}: unsupported NUP header (size {hsize:#x}, flags {flags:#x})')
            if fsize != self.size:
                raise BuildError(f'{self.path.name}: size {self.size} does not match superblock {fsize}')
            if toc_off != hsize or blob % 16 or blob < toc_off + toc_size or blob > fsize or toc_size < TOC.size:
                raise BuildError(f'{self.path.name}: invalid NUP region bounds')
            if not npk:
                raise BuildError(f'{self.path.name}: NUP contains no packages')
            self._f.seek(toc_off)
            toc = self._f.read(toc_size)
            if len(toc) != toc_size:
                raise BuildError(f'{self.path.name}: NUP TOC truncated')
            if hashlib.sha256(toc).digest() != toc_sha:
                raise BuildError(f'{self.path.name}: NUP TOC SHA-256 mismatch (corrupted archive)')
            self.toc = toc
            self.blob = blob
            tm, tpk, nd, nf, pool, pool_size, _ = TOC.unpack_from(toc, 0)
            if tm != TOC_MAGIC or tpk != npk:
                raise BuildError(f'{self.path.name}: invalid NUP TOC header')
            self.nd = nd
            self.nf = nf
            self.o_pkg = TOC.size
            self.o_dir = self.o_pkg + PKG.size * npk
            self.o_file = self.o_dir + DIR.size * nd
            self.o_kids = self.o_file + FILE.size * nf
            if nd >= NONE or self.o_kids > toc_size or pool < self.o_kids or pool + pool_size > toc_size:
                raise BuildError(f'{self.path.name}: NUP TOC records out of bounds')
            self.pool = pool
            self.pool_end = pool + pool_size
            nkids = sum(DIR.unpack_from(toc, self.o_dir + DIR.size * d)[3] for d in range(nd))
            if self.o_kids + 4 * nkids > pool:
                raise BuildError(f'{self.path.name}: NUP children array overlaps string pool')
            self.kids = struct.unpack_from(f'<{nkids}I', toc, self.o_kids)
            self.packages = []
            for i in range(npk):
                tid, root, exe, rom, ver, kind, pflags, _r1, _r2, moff, msize, _r3 = PKG.unpack_from(toc, self.o_pkg + PKG.size * i)
                if kind >= 5 or (pflags & ~1):
                    raise BuildError(f'{self.path.name}: package {i} has unsupported kind {kind} or flags {pflags:#x}')
                if root >= nd or any(d != NONE and d >= nd for d in (exe, rom)):
                    raise BuildError(f'{self.path.name}: package {i} references out-of-bounds directory')
                if moff and (moff < toc_off + toc_size or moff + msize > fsize):
                    raise BuildError(f'{self.path.name}: package {i} metadata out of bounds')
                self.packages.append(_Pkg(i, tid, root, exe, rom, ver, kind, pflags))
            self._validate_records()
        except BaseException:
            self.close()
            raise

    def close(self):
        if self._f:
            self._f.close()
            self._f = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()

    def _name(self, node):
        off = self.o_dir + DIR.size * node if node < self.nd else self.o_file + FILE.size * (node - self.nd)
        no, nl = struct.unpack_from('<II', self.toc, off)
        if no + nl > self.pool_end - self.pool:
            raise BuildError(f'{self.path.name}: string offset out of bounds')
        raw = self.toc[self.pool + no:self.pool + no + nl]
        if not raw or b'/' in raw or b'\\' in raw or b'\0' in raw or raw in (b'.', b'..'):
            raise BuildError(f'{self.path.name}: unsafe entry name {raw!r}')
        return raw.decode('utf-8')

    def _validate_records(self):
        nk = len(self.kids)
        total = self.nd + self.nf
        for d in range(self.nd):
            _no, _nl, first, count, _ = DIR.unpack_from(self.toc, self.o_dir + DIR.size * d)
            if first + count > nk:
                raise BuildError(f'{self.path.name}: directory {d} children out of bounds')
            for s in range(first, first + count):
                if self.kids[s] >= total:
                    raise BuildError(f'{self.path.name}: directory {d} child out of range')
        for i in range(self.nf):
            _no, _nl, size, off, stored, _sha, codec, cflags, _r1, _ = FILE.unpack_from(self.toc, self.o_file + FILE.size * i)
            if codec not in (RAW, ZSTD) or cflags:
                raise BuildError(f'{self.path.name}: file {i} has unsupported codec {codec} / flags {cflags:#x}')
            if size == 0:
                if stored or codec:
                    raise BuildError(f'{self.path.name}: empty file {i} has extent')
            elif not stored or off < self.blob or off + stored > self.size:
                raise BuildError(f'{self.path.name}: file {i} extent out of bounds')
            elif codec == RAW and stored != size:
                raise BuildError(f'{self.path.name}: raw file {i} size mismatch ({stored} != {size})')

    def app_title_id(self):
        bases = [p for p in self.packages if p.kind == BASE]
        if bases:
            return min(p.title_id for p in bases)
        updates = [p for p in self.packages if p.kind == UPDATE]
        if updates:
            return min(p.title_id & ~0x800 for p in updates)
        raise BuildError(f'{self.path.name}: NUP contains no base or update package')

    def versions(self):
        out = {}
        app = self.app_title_id()
        for p in self.packages:
            if p.kind == BASE and p.title_id == app:
                out[f'v{p.version}'] = p
            elif p.kind == UPDATE and (p.title_id & ~0x800) == app:
                out[f'v{p.version}'] = p
        return out

    def addons(self):
        app = self.app_title_id()
        return sorted(
            [p for p in self.packages if p.kind == ADDON and p.title_id >= app + 0x1000],
            key=lambda p: p.title_id,
        )

    def _walk_dir(self, dir_node, prefix=''):
        """Yield (relative POSIX path, file_node) recursively under dir_node."""
        _no, _nl, first, count, _ = DIR.unpack_from(self.toc, self.o_dir + DIR.size * dir_node)
        for s in range(first, first + count):
            child = self.kids[s]
            name = self._name(child)
            rel = f'{prefix}/{name}' if prefix else name
            if child < self.nd:
                yield from self._walk_dir(child, rel)
            else:
                yield rel, child

    def _extract_file(self, file_node, dst):
        _no, _nl, size, off, stored, sha, codec, _cflags, _r1, _ = FILE.unpack_from(self.toc, self.o_file + FILE.size * (file_node - self.nd))
        dst.parent.mkdir(parents=True, exist_ok=True)
        tmp = dst.with_name(dst.name + '.part')
        h = hashlib.sha256()
        written = 0
        try:
            with tmp.open('wb') as out:
                if size == 0:
                    pass
                elif codec == RAW:
                    self._f.seek(off)
                    left = size
                    while left > 0:
                        chunk = self._f.read(min(CHUNK, left))
                        if not chunk:
                            raise BuildError(f'{self.path.name}: unexpected EOF extracting {dst.name}')
                        out.write(chunk)
                        h.update(chunk)
                        written += len(chunk)
                        left -= len(chunk)
                else:
                    zstd = dumps.zstd_mod()
                    reader = _SliceReader(self._f, off, stored)
                    with zstd.ZstdFile(reader) as zf:
                        while True:
                            chunk = zf.read(CHUNK)
                            if not chunk:
                                break
                            out.write(chunk)
                            h.update(chunk)
                            written += len(chunk)
            if written != size:
                raise BuildError(f'{self.path.name}: size mismatch extracting {dst.name} ({written} != {size})')
            if h.digest() != sha:
                raise BuildError(f'{self.path.name}: SHA-256 mismatch extracting {dst.name}')
            os.replace(tmp, dst)
        except BaseException:
            tmp.unlink(missing_ok=True)
            raise
        return written

    def extract_tree(self, dir_node, dst_root, progress=None):
        if dir_node == NONE:
            return 0, 0
        files = list(self._walk_dir(dir_node))
        n = b = 0
        for i, (rel, fnode) in enumerate(files):
            b += self._extract_file(fnode, dst_root / rel)
            n += 1
            if progress and (n == len(files) or n % 64 == 0):
                progress(n, len(files), b)
        return n, b


def inspect_nup(path):
    """Return a dict describing the NUP archive for porter inspect / pipeline."""
    with NupReader(path) as nr:
        app = nr.app_title_id()
        vers = nr.versions()
        addons = nr.addons()
        base = next((p for p in nr.packages if p.kind == BASE and p.title_id == app), None)
        updates = [p for p in nr.packages if p.kind == UPDATE and (p.title_id & ~0x800) == app]
        return dict(
            title_id=f'{app:016X}',
            app=app,
            base=f'base v{base.version}' if base else f'standalone update v{max(updates, key=lambda u: u.version).version}',
            versions=sorted(vers, key=nsp.vnum),
            updates=[{'version': f'v{u.version}', 'file': Path(path).name, 'standalone': u.standalone} for u in sorted(updates, key=lambda u: u.version)],
            dlc=[{'title_id': f'{a.title_id:016X}', 'file': Path(path).name} for a in addons],
            compressed=[],
        )


def _source_key(path, version):
    p = Path(path).resolve()
    st = p.stat()
    return nsp.fingerprint('nup-v1', p.name, st.st_size, st.st_mtime_ns, version)


def extract_nup(path, dst_extract, version, dst_aoc, progress=None):
    """Extract ExeFS, RomFS (into dst_extract/<version>/) and DLC (into dst_aoc/<idx>/) from a NUP file.
    Reuses existing outputs when nup.key matches. Returns (game_dir, aoc_dir_or_None)."""
    path = Path(path).expanduser().resolve()
    dst_extract = Path(dst_extract)
    out = dst_extract / version
    kf = out / 'nup.key'
    aoc_kf = Path(dst_aoc).with_name('aoc.nup.key') if dst_aoc else None
    key = _source_key(path, version)
    with NupReader(path) as nr:
        app = nr.app_title_id()
        vers = nr.versions()
        if version not in vers:
            raise BuildError(f'{path.name}: version {version} not found (has: {", ".join(sorted(vers, key=nsp.vnum))})')
        pkg = vers[version]
        addons = nr.addons()
        base = next((p for p in nr.packages if p.kind == BASE and p.title_id == app), None)
        need_game = not ((out / 'ExeFS/main').is_file() and (out / 'RomFS').is_dir() and nsp.reused(kf, key) is not None)
        if need_game:
            tmp = dst_extract / f'{version}.partial'
            nsp.rmtree(tmp)
            (tmp / 'ExeFS').mkdir(parents=True)
            (tmp / 'RomFS').mkdir(parents=True)
            if pkg.kind == UPDATE and not pkg.standalone:
                if not base:
                    raise BuildError(f'{path.name}: delta update {version} requires a base package inside the NUP')
                nr.extract_tree(base.exefs, tmp / 'ExeFS', progress)
                nr.extract_tree(base.romfs, tmp / 'RomFS', progress)
            elif pkg.kind == UPDATE and base and (pkg.exefs == NONE or pkg.romfs == NONE):
                if pkg.exefs == NONE:
                    nr.extract_tree(base.exefs, tmp / 'ExeFS', progress)
                if pkg.romfs == NONE:
                    nr.extract_tree(base.romfs, tmp / 'RomFS', progress)
            nr.extract_tree(pkg.exefs, tmp / 'ExeFS', progress)
            nr.extract_tree(pkg.romfs, tmp / 'RomFS', progress)
            nsp.swap_in(tmp, out)
            kf.write_text(f'{key}\n{version}\n', encoding='utf-8')
        aoc_out = None
        if addons and dst_aoc:
            dst_aoc = Path(dst_aoc)
            need_aoc = not (dst_aoc.is_dir() and aoc_kf and nsp.reused(aoc_kf, key) is not None)
            if need_aoc:
                tmp_a = dst_aoc.with_name(dst_aoc.name + '.partial')
                nsp.rmtree(tmp_a)
                tmp_a.mkdir(parents=True)
                for a in addons:
                    idx = a.title_id - app - 0x1000
                    nr.extract_tree(a.romfs, tmp_a / str(idx))
                nsp.swap_in(tmp_a, dst_aoc)
                if aoc_kf:
                    aoc_kf.write_text(f'{key}\n{len(addons)} DLC\n', encoding='utf-8')
            aoc_out = dst_aoc
    return out, aoc_out
