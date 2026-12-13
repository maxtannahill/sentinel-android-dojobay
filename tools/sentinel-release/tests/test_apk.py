import glob
import os
import shutil
import subprocess
import tempfile
import unittest

import fixtures
from sentinel_release import apk
from sentinel_release.errors import ReleaseError


class ApkTest(unittest.TestCase):
    def _write(self, data):
        d = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, d)
        path = os.path.join(d, "t.apk")
        with open(path, "wb") as f:
            f.write(data)
        return path

    def test_synthetic_apk(self):
        info = apk.read_apk(self._write(fixtures.build_apk("com.samourai.sentinel", 60100000)))
        self.assertEqual((info.package, info.version_code, info.cert_sha256, info.scheme),
                         ("com.samourai.sentinel", 60100000, fixtures.TEST_CERT_SHA256, "v2"))

    def test_unsigned_apk_is_rejected(self):
        import io
        import zipfile
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("AndroidManifest.xml", fixtures.build_manifest("com.samourai.sentinel", 1))
        with self.assertRaises(ReleaseError) as cm:
            apk.read_apk(self._write(buf.getvalue()))
        self.assertEqual(cm.exception.code, "apk-format")

    def test_garbage_manifest(self):
        with self.assertRaises(ReleaseError):
            apk.parse_manifest(b"\x03\x00\x08\x00\xff\xff\x00\x00" + b"\x00" * 20)

    @unittest.skipUnless(os.environ.get("SENTINEL_RELEASE_REAL_APK"), "set SENTINEL_RELEASE_REAL_APK to a real APK to cross-check with apksigner")
    def test_real_apk_matches_apksigner(self):
        path = os.environ["SENTINEL_RELEASE_REAL_APK"]
        tool = shutil.which("apksigner")
        info = apk.read_apk(path)
        if tool:
            out = subprocess.run([tool, "verify", "--print-certs", path], capture_output=True, text=True).stdout
            self.assertIn(info.cert_sha256, out.lower())


if __name__ == "__main__":
    unittest.main()
