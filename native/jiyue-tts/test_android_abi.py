"""Check each Android artifact, including imports that could load a plugin."""

import os
import re
import subprocess
import unittest

from catalog import BUILD


class AndroidTest(unittest.TestCase):
    def test_native_dependencies(self):
        root = BUILD / "android"
        objdump = os.environ.get("OBJDUMP", "objdump")
        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            with self.subTest(abi=abi):
                lib = root / abi / "libjiyue_tts.so"
                headers = subprocess.check_output([objdump, "-p", lib], text=True)
                deps = set(re.findall(r"\bNEEDED\s+(\S+)", headers))
                self.assertTrue({"libc.so", "libm.so"}.issubset(deps))
                self.assertFalse(deps - {"libc.so", "libm.so", "libdl.so"})
                symbols = subprocess.check_output([objdump, "-T", lib], text=True)
                imports = {ln.split()[-1].split("@")[0] for ln in symbols.splitlines() if "*UND*" in ln}
                self.assertIn("malloc", imports)
                self.assertFalse(imports & {"dlopen", "android_dlopen_ext", "dlsym", "socket", "connect",
                                            "send", "sendto", "getaddrinfo", "gethostbyname", "execve"})
                for export in ("jy_open", "jy_close", "jy_synthesize", "Java_com_jiyue_reader_JiyueTts_render"):
                    self.assertRegex(symbols, rf"\b{export}\b")
