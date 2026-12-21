import hashlib
import io
import json
import lzma
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path


class RuntimeBundleTests(unittest.TestCase):
    def test_old_inputs_drop_only_converter_files(self):
        site = "usr/local/lib/python3.12/site-packages/"
        removed = [
            "usr/local/bin/pnnx",
            site + "pnnx/pnnx",
            site + "pnnx/utils/export.py",
            site + "pnnx-20260526.dist-info/METADATA",
        ]
        retained = [
            site + "pnnx_extra/test.py",
            site + "pnnx-tools.dist-info/METADATA",
            site + "ddddocr/common_det.onnx",
            site + "onnxruntime/lib.so",
            "usr/local/bin/python3.12",
        ]
        for official in (True, False):
            with self.subTest(official=official), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                files = root / "artifacts"
                assets = root / "android/app/src/main/assets"
                for folder in (files, assets, root / "scripts", root / "runtime"):
                    folder.mkdir(parents=True)
                script = root / "scripts/pack_runtime.py"
                shutil.copyfile(
                    Path(__file__).parents[1] / "scripts/pack_runtime.py", script
                )
                (root / "runtime/CHANGELOG.md").write_text("release")
                (root / "UPSTREAM.json").write_text('{"mower":{"commit":"abc"}}')
                if official:
                    data = io.BytesIO()
                    with zipfile.ZipFile(data, "w") as archive:
                        for name in removed + retained:
                            archive.writestr(name, name)
                        archive.writestr(
                            ".symlinks.json",
                            json.dumps(
                                {
                                    "usr/local/bin/python": "python3.12",
                                    site + "pnnx/link": "pnnx",
                                }
                            ),
                        )
                    (files / "upstream-python-runtime.zip.xz").write_bytes(
                        lzma.compress(data.getvalue())
                    )
                else:
                    with tarfile.open(files / "runtime-rootfs.tar", "w") as archive:
                        for name in removed + retained:
                            info = tarfile.TarInfo("./" + name)
                            info.size = len(name)
                            archive.addfile(info, io.BytesIO(name.encode()))
                        link = tarfile.TarInfo("usr/local/bin/python")
                        link.type = tarfile.SYMTYPE
                        link.linkname = "python3.12"
                        archive.addfile(link)
                subprocess.run([sys.executable, script, "--reuse-rootfs"], check=True)
                payload = (assets / "python-runtime.zip.xz").read_bytes()
                self.assertEqual(
                    hashlib.sha256(payload).hexdigest(),
                    (assets / "python-runtime.sha256").read_text().strip(),
                )
                with zipfile.ZipFile(io.BytesIO(lzma.decompress(payload))) as archive:
                    for name in removed:
                        self.assertNotIn(name, archive.namelist())
                    for name in retained:
                        self.assertEqual(archive.read(name), name.encode())
                    self.assertEqual(
                        json.loads(archive.read(".symlinks.json")),
                        {"usr/local/bin/python": "python3.12"},
                    )
