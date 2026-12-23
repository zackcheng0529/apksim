#!/usr/bin/env python3
"""Exercise release signing decisions without a keychain or an Apple submission."""
import plistlib
import runpy
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import call, patch

sign = runpy.run_path(str(Path(__file__).with_name("sign-macos.py")))


class SigningChecks(unittest.TestCase):
    def test_headers(self):
        for header in ("cffaedfe0c000001", "cafebabe00000002", "cafebabf00000002"):
            self.assertTrue(sign["is_macho"](bytes.fromhex(header)))
        self.assertFalse(sign["is_macho"](bytes.fromhex("cafebabe00000042")))  # Java 22

    @patch("time.sleep")
    @patch("subprocess.run")
    def test_retry_only_failed_ticket(self, run, sleep):
        run.side_effect = [None, subprocess.CalledProcessError(1, "codesign"), None]
        sign["check_tickets"]([Path("java"), Path("client")])
        self.assertEqual([c.args[0][-1].name for c in run.call_args_list], ["java", "client", "client"])
        sleep.assert_called_once_with(10)

    @patch("time.monotonic", side_effect=[0, 598, 600])
    @patch("time.sleep")
    @patch("subprocess.run", side_effect=subprocess.CalledProcessError(1, "codesign"))
    def test_retry_deadline(self, run, sleep, clock):
        with self.assertRaises(subprocess.CalledProcessError):
            sign["check_tickets"]([Path("java")])
        sleep.assert_called_once_with(2)

    @patch("subprocess.run")
    def test_rejection_fetches_log_even_on_error(self, run):
        run.return_value = subprocess.CompletedProcess([], 1, '{"status":"Invalid","id":"test-id"}')
        with self.assertRaises(SystemExit):
            sign["submit"]("test.zip", ["--keychain-profile", "test"])
        self.assertEqual(run.call_args_list[-1], call(
            ("xcrun", "notarytool", "log", "test-id", "--keychain-profile", "test"), check=True))

    @patch("subprocess.run")
    def test_no_response_fails_closed(self, run):
        run.return_value = subprocess.CompletedProcess([], 1, "")
        with self.assertRaises(subprocess.CalledProcessError):
            sign["submit"]("test.zip", [])
        run.assert_called_once()

    def test_java_entitlements(self):
        # Signing drops Temurin's list: 0.99.0 to 0.103.0 lacked the last of these, and no Flutter app started (issue 1207).
        self.assertEqual(sign["JAVA_ENTITLEMENTS"], {f"com.apple.security.cs.{name}": True for name in (
            "allow-dyld-environment-variables", "allow-jit", "allow-unsigned-executable-memory", "disable-library-validation")})
        with tempfile.TemporaryDirectory() as directory:
            plist = sign["write_entitlements"](Path(directory))
            self.assertEqual(plistlib.loads(plist.read_bytes()), sign["JAVA_ENTITLEMENTS"])

    @patch("subprocess.run")
    def test_java_without_an_entitlement_is_refused(self, run):
        for name in sign["JAVA_ENTITLEMENTS"]:
            run.reset_mock()
            signed = {key: True for key in sign["JAVA_ENTITLEMENTS"] if key != name}
            run.return_value = subprocess.CompletedProcess([], 0, plistlib.dumps(signed))
            with self.assertRaises(SystemExit):
                sign["check_java"](Path("java"), Path("unused"))
            run.assert_called_once()  # refused before anything is built or run

    @patch("subprocess.run")
    def test_only_java_is_signed_with_entitlements(self, run):
        with tempfile.TemporaryDirectory() as directory, tempfile.TemporaryDirectory() as tmp:
            root, tmp = Path(directory), Path(tmp)
            lib, java = root / "work/runtime/lib", root / "work/jre/bin/java"
            lib.mkdir(parents=True)
            java.parent.mkdir(parents=True)
            native = "META-INF/native/libconscrypt_openjdk_jni-osx-aarch_64.dylib"
            for name, entry in (("conscrypt-openjdk-uber-1.jar", native), ("shadows-framework-1.jar", "other")):
                with zipfile.ZipFile(lib / name, "w") as jar:
                    jar.writestr(entry, b"")
            for path in (java, java.with_name("keytool"), root / "work/runtime/libhost.dylib"):
                path.write_bytes(bytes.fromhex("cffaedfe0c000001"))
            sign["prepare_tree"](root, "IDENTITY", tmp, "KEYCHAIN")
            signed = {c.args[0][-1].name: c.args[0] for c in run.call_args_list if c.args[0][:2] == ("codesign", "--force")}
            self.assertEqual(set(signed), {"java", "keytool", "libhost.dylib", Path(native).name})
            for name, command in signed.items():
                self.assertIn("IDENTITY", command)
                self.assertIn("--timestamp", command)
                self.assertEqual(command[command.index("--keychain") + 1], "KEYCHAIN")
                self.assertEqual("--entitlements" in command, name == "java")
            command = signed["java"]
            plist = plistlib.loads(command[command.index("--entitlements") + 1].read_bytes())
            self.assertEqual(plist, sign["JAVA_ENTITLEMENTS"])


if __name__ == "__main__":
    unittest.main()
