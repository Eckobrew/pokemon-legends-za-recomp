import hashlib, struct, tempfile, unittest
from pathlib import Path

from porter import dumps, nup_input
from porter.upstream import BuildError


def _make_nup(path, *, standalone_update=True, use_zstd=True, corrupt_toc=False):
    """Build a minimal valid NUP v1 file with an update (standalone or delta) and an addon DLC."""
    zstd = dumps.zstd_mod()
    pool = bytearray()
    pool_map = {}

    def intern(name):
        b = name.encode('utf-8')
        if b not in pool_map:
            pool_map[b] = (len(pool), len(b))
            pool.extend(b)
        return pool_map[b]

    blob = bytearray()
    files = []  # (name, raw_bytes, codec)

    def add_file(name, data, compress=False):
        idx = len(files)
        sha = hashlib.sha256(data).digest()
        codec = 1 if (compress and data) else 0
        stored = zstd.compress(data) if codec == 1 else data
        while len(blob) % 16:
            blob.append(0)
        off = len(blob)
        blob.extend(stored)
        files.append((name, len(data), off, len(stored), sha, codec))
        return idx

    f_main = add_file('main', b'NSO0' + b'A' * 64, compress=use_zstd)
    f_rom = add_file('data.bin', b'ROMDATA' * 32, compress=use_zstd)
    f_dlc = add_file('dlc.bin', b'DLCDATA' * 8, compress=False)

    dirs = []  # list of (name, child_refs) where child_ref is ('d', i) or ('f', i)
    def add_dir(name, children):
        idx = len(dirs)
        dirs.append((name, sorted(children, key=lambda c: (dirs[c[1]][0] if c[0] == 'd' else files[c[1]][0]).encode('utf-8'))))
        return idx

    d_exe = add_dir('exefs', [('f', f_main)])
    d_rom = add_dir('romfs', [('f', f_rom)])
    d_u_root = add_dir('update_root', [('d', d_exe), ('d', d_rom)])
    d_dlc_rom = add_dir('romfs', [('f', f_dlc)])
    d_dlc_root = add_dir('addon_root', [('d', d_dlc_rom)])

    nd = len(dirs)
    kids = []
    dir_recs = []
    for name, ch in dirs:
        no, nl = intern(name)
        first = len(kids)
        for kind, idx in ch:
            kids.append(idx if kind == 'd' else (nd + idx))
        dir_recs.append(nup_input.DIR.pack(no, nl, first, len(ch), 0))

    # Align blob start past superblock + TOC
    pkg_recs = [
        nup_input.PKG.pack(0x0100F43008C44800, d_u_root, d_exe, d_rom, 393216, 1, 1 if standalone_update else 0, 0, 0, 0, 0, b'\0' * 20),
        nup_input.PKG.pack(0x0100F43008C45002, d_dlc_root, nup_input.NONE, d_dlc_rom, 0, 2, 0, 0, 0, 0, 0, b'\0' * 20),
    ]
    # Intern file names before computing TOC size and blob offset.
    file_name_refs = [intern(name) for name, *_ in files]
    file_recs_dummy = b'\0' * (nup_input.FILE.size * len(files))
    kids_bytes = struct.pack(f'<{len(kids)}I', *kids)
    pool_off = nup_input.TOC.size + len(pkg_recs) * nup_input.PKG.size + len(dir_recs) * nup_input.DIR.size + len(file_recs_dummy) + len(kids_bytes)
    toc_size = pool_off + len(pool)
    blob_off = (nup_input.SB.size + toc_size + 15) & ~15

    file_recs = []
    for (no, nl), (_name, size, rel_off, stored, sha, codec) in zip(file_name_refs, files):
        file_recs.append(nup_input.FILE.pack(no, nl, size, blob_off + rel_off if size else 0, stored if size else 0, sha, codec, 0, 0, b'\0' * 12))

    # Rebuild TOC with actual pool (all names already interned)
    toc = bytearray()
    toc.extend(nup_input.TOC.pack(nup_input.TOC_MAGIC, len(pkg_recs), nd, len(files), pool_off, len(pool), 0))
    for r in pkg_recs: toc.extend(r)
    for r in dir_recs: toc.extend(r)
    for r in file_recs: toc.extend(r)
    toc.extend(kids_bytes)
    toc.extend(pool)
    assert len(toc) == toc_size
    toc_sha = hashlib.sha256(toc).digest()
    if corrupt_toc:
        toc[-1] ^= 0xFF
    pad = b'\0' * (blob_off - (nup_input.SB.size + toc_size))
    fsize = blob_off + len(blob)
    sb = nup_input.SB.pack(nup_input.MAGIC, nup_input.SB.size, 1, nup_input.SB.size, toc_size, toc_sha, blob_off, fsize, len(pkg_recs), 0, b'\0' * 16, b'\0' * 32)
    Path(path).write_bytes(sb + bytes(toc) + pad + bytes(blob))


class TestNupInput(unittest.TestCase):
    def test_inspect_and_extract_standalone_update_and_dlc(self):
        with tempfile.TemporaryDirectory(prefix='nx2a_nup_') as tmp:
            t = Path(tmp)
            p = t / 'sample.nup'
            _make_nup(p)
            self.assertTrue(nup_input.is_nup(p))
            info = nup_input.inspect_nup(p)
            self.assertEqual(info['title_id'], '0100F43008C44000')
            self.assertEqual(info['versions'], ['v393216'])
            self.assertEqual(len(info['dlc']), 1)
            self.assertEqual(info['dlc'][0]['title_id'], '0100F43008C45002')

            gdir, adir = nup_input.extract_nup(p, t / 'extract', 'v393216', t / 'aoc')
            self.assertEqual((gdir / 'ExeFS/main').read_bytes(), b'NSO0' + b'A' * 64)
            self.assertEqual((gdir / 'RomFS/data.bin').read_bytes(), b'ROMDATA' * 32)
            self.assertEqual((adir / '2/dlc.bin').read_bytes(), b'DLCDATA' * 8)

    def test_corrupt_toc_sha256_rejected(self):
        with tempfile.TemporaryDirectory(prefix='nx2a_nup_') as tmp:
            p = Path(tmp) / 'bad.nup'
            _make_nup(p, corrupt_toc=True)
            with self.assertRaises(BuildError):
                nup_input.inspect_nup(p)


if __name__ == '__main__':
    unittest.main()
