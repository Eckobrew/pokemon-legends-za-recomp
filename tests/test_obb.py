import hashlib, struct, tempfile, unittest, zlib
from pathlib import Path

from porter import obb
from porter.upstream import BuildError


class TestObb(unittest.TestCase):
    def test_pack_and_verify_roundtrip(self):
        with tempfile.TemporaryDirectory(prefix='nx2a_obb_') as tmp:
            t = Path(tmp)
            src = t / 'data'
            (src / 'mods').mkdir(parents=True)
            (src / 'RomFS/sub').mkdir(parents=True)
            (src / 'mods/main.patched.bin').write_bytes(b'EXE' * 1000)
            (src / 'RomFS/sub/hello.bin').write_bytes(bytes(range(256)) * 40)
            (src / 'env.txt').write_text('DM_LANG=en-US\n', encoding='utf-8')
            (src / 'empty.bin').write_bytes(b'')

            out = obb.pack(src, t / 'out', 'org.nx2a.sample', 12345)
            self.assertEqual(out.name, 'main.12345.org.nx2a.sample.obb')
            info = obb.verify(out)
            self.assertEqual(info['format_version'], 1)
            self.assertEqual(info['version_code'], 12345)
            self.assertEqual(info['files'], 4)
            self.assertEqual(info['paths'], sorted([
                'RomFS/sub/hello.bin',
                'empty.bin',
                'env.txt',
                'mods/main.patched.bin',
            ]))
            # Verify raw binary layout matches obb_android.c expectations.
            raw = out.read_bytes()
            magic, fver, count, total, vcode, resv = struct.unpack_from('<8sIIQII', raw, 0)
            self.assertEqual((magic, fver, count, vcode, resv), (b'NX2AOBB1', 1, 4, 12345, 0))
            self.assertEqual(total, info['bytes'])

    def test_verify_detects_crc_corruption(self):
        with tempfile.TemporaryDirectory(prefix='nx2a_obb_') as tmp:
            t = Path(tmp)
            src = t / 'data'
            src.mkdir()
            (src / 'a.bin').write_bytes(b'hello world' * 100)
            out = obb.pack(src, t / 'out', 'org.nx2a.sample', 1)
            buf = bytearray(out.read_bytes())
            buf[-1] ^= 0xFF
            out.write_bytes(buf)
            with self.assertRaises(BuildError):
                obb.verify(out)

    def test_safe_rel_rejects_traversal(self):
        self.assertFalse(obb._safe_rel('../evil'))
        self.assertFalse(obb._safe_rel('a/../../evil'))
        self.assertFalse(obb._safe_rel('/abs/path'))
        self.assertFalse(obb._safe_rel('a\\b'))
        self.assertTrue(obb._safe_rel('RomFS/arc/data.trpfs'))


if __name__ == '__main__':
    unittest.main()
