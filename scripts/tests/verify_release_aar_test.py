"""Tests for scripts/verify-release-aar.py, on tiny synthetic ELF files and AARs.

The tests that need a real readelf are skipped without one, but fail on GitHub Actions.
"""

import contextlib
import importlib.util
import io
import os
import shutil
import struct
import sys
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "verify-release-aar.py"
spec = importlib.util.spec_from_file_location("verify_release_aar", SCRIPT)
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)

GOOD = "Java_example_Library_nativeWork"


def find_readelf():
    # The NDK's llvm-readelf is what the publish build uses; otherwise any readelf on PATH.
    roots = [os.environ.get("ANDROID_HOME"), str(Path.home() / "Library/Android/sdk")]
    for root in filter(None, roots):
        found = sorted(Path(root).glob("ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-readelf"))
        if found:
            return str(found[-1])
    return shutil.which("llvm-readelf") or shutil.which("readelf")


READELF = find_readelf()
ON_GITHUB_ACTIONS = os.environ.get("GITHUB_ACTIONS") == "true"
NO_READELF = "no llvm-readelf or readelf found"
if READELF is None:
    print(f"warning: {NO_READELF}", file=sys.stderr)


def elf(abi, defined=(GOOD,), undefined=()):
    """A minimal shared object: header, .dynstr, .dynsym, .shstrtab and section headers."""
    elf_class, machine = guard.ABIS[abi]
    wide = elf_class == 2
    header_size, section_size, symbol_size = (64, 64, 24) if wide else (52, 40, 16)

    strings = b"\0"
    symbols = bytes(symbol_size)
    for name, section in [(n, 1) for n in defined] + [(n, 0) for n in undefined]:
        offset = len(strings)
        strings += name.encode() + b"\0"
        if wide:
            symbols += struct.pack("<IBBHQQ", offset, 0x12, 0, section, 0, 0)
        else:
            symbols += struct.pack("<IIIBBH", offset, 0, 0, 0x12, 0, section)
    names = b"\0.dynstr\0.dynsym\0.shstrtab\0"

    strings_at = header_size
    symbols_at = strings_at + len(strings)
    names_at = symbols_at + len(symbols)
    sections_at = names_at + len(names)

    def section(name, kind, offset, size, link=0, info=0, entry=0):
        layout = "<IIQQQQIIQQ" if wide else "<IIIIIIIIII"
        flags = 2 if kind in (3, 11) and name != 17 else 0
        return struct.pack(layout, name, kind, flags, 0, offset, size, link, info, 1, entry)

    sections = (
        bytes(section_size)
        + section(1, 3, strings_at, len(strings))
        + section(9, 11, symbols_at, len(symbols), link=1, info=1, entry=symbol_size)
        + section(17, 3, names_at, len(names))
    )
    ident = b"\x7fELF" + bytes([elf_class, 1, 1]) + bytes(9)
    layout = "<HHIQQQIHHHHHH" if wide else "<HHIIIIIHHHHHH"
    header = ident + struct.pack(
        layout, 3, machine, 1, 0, 0, sections_at, 0, header_size, 0, 0, section_size, 4, 3
    )
    return header + strings + symbols + names + sections


class VerifyReleaseAarTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def libraries(self):
        return {f"jni/{abi}/{guard.LIBRARY}": elf(abi) for abi in guard.ABIS}

    def aar(self, entries):
        path = self.root / "backend-lib-release.aar"
        with zipfile.ZipFile(path, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
        return path

    def fake_readelf(self, body):
        path = self.root / "fake-readelf"
        path.write_text(f"#!{sys.executable} -I\nimport sys\n{body}\n")
        path.chmod(0o755)
        return str(path)

    def run_guard(self, entries, readelf=READELF):
        return guard.verify(self.aar(entries), readelf)

    def assert_refused(self, problems, text):
        self.assertTrue(any(text in problem for problem in problems), problems)


@unittest.skipIf(READELF is None and not ON_GITHUB_ACTIONS, NO_READELF)
class RealReadelfTest(VerifyReleaseAarTest):
    def setUp(self):
        self.assertIsNotNone(READELF, f"{NO_READELF}; required on GitHub Actions")
        super().setUp()

    def test_accepts_production_libraries(self):
        self.assertEqual([], self.run_guard(self.libraries()))

    def test_refuses_each_missing_abi(self):
        for name in self.libraries():
            entries = self.libraries()
            del entries[name]
            self.assert_refused(self.run_guard(entries), f"missing {name}")

    def test_refuses_test_only_exports_in_each_abi(self):
        for abi in guard.ABIS:
            for symbol in ("Java_a_B_treeStateFixtureNative", "Java_a_B_nativeSealBenchmark"):
                entries = self.libraries()
                entries[f"jni/{abi}/{guard.LIBRARY}"] = elf(abi, defined=(GOOD, symbol))
                self.assert_refused(self.run_guard(entries), symbol)

    def test_ignores_undefined_references(self):
        entries = self.libraries()
        entries[f"jni/x86/{guard.LIBRARY}"] = elf("x86", undefined=("someFixtureNative",))
        self.assertEqual([], self.run_guard(entries))

    def test_refuses_truncated_elf(self):
        for abi in guard.ABIS:
            whole = elf(abi)
            for length in (0, 10, 40, len(whole) // 2, len(whole) - 1):
                entries = self.libraries()
                entries[f"jni/{abi}/{guard.LIBRARY}"] = whole[:length]
                self.assertNotEqual([], self.run_guard(entries), (abi, length))

    def test_refuses_wrong_architecture(self):
        entries = self.libraries()
        entries[f"jni/x86/{guard.LIBRARY}"] = elf("x86_64")
        self.assert_refused(self.run_guard(entries), "not an ELF library for this ABI")

    def test_refuses_library_without_jni_exports(self):
        entries = self.libraries()
        entries[f"jni/x86/{guard.LIBRARY}"] = elf("x86", defined=("plain",))
        self.assert_refused(self.run_guard(entries), "no defined Java_ export")

    def test_refuses_unexpected_library_location(self):
        entries = self.libraries()
        entries[f"jni/riscv64/{guard.LIBRARY}"] = b"anything"
        self.assert_refused(self.run_guard(entries), "unexpected library")

    def test_refuses_duplicate_entries(self):
        path = self.aar(self.libraries())
        with warnings.catch_warnings():
            warnings.simplefilter("ignore")
            with zipfile.ZipFile(path, "a") as archive:
                archive.writestr(f"jni/x86/{guard.LIBRARY}", elf("x86"))
        self.assert_refused(guard.verify(path, READELF), "duplicate zip entries")

    def test_exit_status(self):
        for entries, status in ((self.libraries(), 0), ({}, 1)):
            path = self.aar(entries)
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(status, guard.main(["--readelf", READELF, str(path)]))


class ToolFailureTest(VerifyReleaseAarTest):
    TABLE = (
        "print(\"Symbol table '.dynsym' contains %d entries:\")\n"
        "print('   1: 0000000000000000     0 FUNC    GLOBAL DEFAULT    1 Java_a')"
    )

    def test_fake_tool_baseline_is_accepted(self):
        self.assertEqual([], self.run_guard(self.libraries(), self.fake_readelf(self.TABLE % 1)))

    def test_refuses_tool_failures(self):
        cases = {
            "nonzero exit": self.TABLE % 1 + "\nsys.exit(1)",
            "warning": self.TABLE % 1 + "\nprint('warning: truncated', file=sys.stderr)",
            "no output": "pass",
            "partial table": self.TABLE % 2,
        }
        for label, body in cases.items():
            problems = self.run_guard(self.libraries(), self.fake_readelf(body))
            self.assertEqual(len(guard.ABIS), len(problems), (label, problems))

    def test_refuses_missing_tool(self):
        problems = self.run_guard(self.libraries(), str(self.root / "absent"))
        self.assert_refused(problems, "could not run")

    def test_refuses_missing_and_corrupt_aar(self):
        self.assert_refused(guard.verify(self.root / "absent.aar", "unused"), "could not read")
        corrupt = self.root / "corrupt.aar"
        corrupt.write_bytes(b"not a zip")
        self.assert_refused(guard.verify(corrupt, "unused"), "could not read")

    def test_runs_readelf_in_the_c_locale(self):
        body = "import os\nassert os.environ.get('LC_ALL') == 'C'\n" + self.TABLE % 1
        self.assertEqual([], self.run_guard(self.libraries(), self.fake_readelf(body)))


if __name__ == "__main__":
    unittest.main()
