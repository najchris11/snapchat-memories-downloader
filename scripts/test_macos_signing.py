"""macOS signing and notarization, with Apple's command line tools replaced by a fake."""

import base64
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

import macos_signing as signing


IDENTITY = "Developer ID Application: Test Person (TEAM123456)"
EXECUTE, DYLIB = 2, 6
TEST_LIBRARY = "exiftool-dist/t/images/EXE.dylib"


def macho(filetype=EXECUTE, payload=b"code"):
    return struct.pack("<IIII", 0xFEEDFACF, 0x0100000C, 0, filetype) + b"\0" * 16 + payload


def fat(filetype=EXECUTE):
    thin = macho(filetype)
    return struct.pack(">II", 0xCAFEBABE, 1) + struct.pack(">IIIII", 0x0100000C, 0, 64, len(thin), 0) + b"\0" * 36 + thin


# A Java class file: the same first four bytes as a universal Mach-O, then the class version.
JAVA_CLASS = struct.pack(">IHH", 0xCAFEBABE, 0, 65) + b"\0" * 200


def zip_bytes(entries):
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries.items():
            info = zipfile.ZipInfo(name, (2026, 1, 2, 3, 4, 6))
            info.external_attr = 0o100755 << 16
            archive.writestr(info, data, zipfile.ZIP_DEFLATED)
    return buffer.getvalue()


def sha256(data):
    return hashlib.sha256(data).hexdigest()


class FakeMac:
    """Records commands and answers like the real tools do."""

    def __init__(self):
        self.commands = []
        self.identities = f'  1) {"A" * 40} "{IDENTITY}"\n     1 valid identities found\n'
        self.details = (
            "CodeDirectory v=20500 size=1 flags=0x10000(runtime) hashes=1+7\n"
            f"Authority={IDENTITY}\nAuthority=Developer ID Certification Authority\n"
            "Timestamp=1 Jan 2026 at 00:00:00\nTeamIdentifier=TEAM123456\n"
        )
        self.details_for = {}
        self.submission = {"id": "sub-1", "status": "Accepted"}
        self.assessment = "app.dmg: accepted\nsource=Notarized Developer ID\n"
        self.fail = {}
        self.seen_files = {}

    def __call__(self, args):
        args = [str(arg) for arg in args]
        self.commands.append(args)
        line = " ".join(args)
        for flag in ("--key", "import"):
            if flag in args:
                path = Path(args[args.index(flag) + 1])
                self.seen_files[flag] = (path, path.read_bytes(), path.stat().st_mode & 0o777)
        for text, remaining in self.fail.items():
            if text in line and remaining:
                self.fail[text] -= 1
                return subprocess.CompletedProcess(args, 1, "", f"{args[0]} broke")
        out = err = ""
        if "find-identity" in args:
            out = self.identities
        elif "list-keychains" in args and "-s" not in args:
            out = '    "/Users/runner/Library/Keychains/login.keychain-db"\n'
        elif args[0] == "codesign" and "--sign" in args:
            target = Path(args[-1])
            target.write_bytes(target.read_bytes() + b"SIGNED")
        elif args[0] == "codesign" and "-dvvv" in args:
            err = self.details_for.get(Path(args[-1]).name, self.details)
        elif "submit" in args:
            out = json.dumps(self.submission)
        elif args[0] == "spctl":
            err = self.assessment
        elif "log" in args:
            Path(args[-1]).write_text('{"issues": []}')
        return subprocess.CompletedProcess(args, 0, out, err)

    def matching(self, *words):
        return [c for c in self.commands if all(word in c for word in words)]


class SigningTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.mac = FakeMac()
        self.output = io.StringIO()
        redirect = contextlib.redirect_stdout(self.output)
        redirect.__enter__()
        self.addCleanup(redirect.__exit__, None, None, None)


class MachODetectionTest(unittest.TestCase):
    def test_thin_and_universal_binaries_are_recognised(self):
        self.assertEqual(signing.macho_filetype(macho(EXECUTE)), EXECUTE)
        self.assertEqual(signing.macho_filetype(macho(DYLIB)), DYLIB)
        self.assertEqual(signing.macho_filetype(fat(DYLIB)), DYLIB)

    def test_java_classes_and_other_files_are_not_binaries(self):
        for data in (JAVA_CLASS, b"#!/bin/bash\n", b"", b"\xca\xfe\xba\xbe"):
            self.assertIsNone(signing.macho_filetype(data))


class KeychainTest(SigningTest):
    def setUp(self):
        super().setUp()
        self.keychain = self.root / "signing.keychain-db"
        self.github_env = self.root / "github_env"
        self.env = {
            "MACOS_CERT_P12_BASE64": base64.b64encode(b"p12 bytes").decode(),
            "MACOS_CERT_PASSWORD": "hunter2",
            "GITHUB_ENV": str(self.github_env),
        }

    def create(self):
        signing.create_keychain(self.keychain, self.env, self.mac)

    def test_missing_secret_is_refused_by_name_before_anything_runs(self):
        for name in ("MACOS_CERT_P12_BASE64", "MACOS_CERT_PASSWORD"):
            env = {**self.env, name: ""}
            with self.assertRaisesRegex(signing.SigningError, name):
                signing.create_keychain(self.keychain, env, self.mac)
        self.assertEqual(self.mac.commands, [])

    def test_certificate_is_imported_privately_and_not_left_on_disk(self):
        self.create()
        path, content, mode = self.mac.seen_files["import"]
        self.assertEqual(content, b"p12 bytes")
        self.assertEqual(mode, 0o600)
        self.assertFalse(path.exists())
        self.assertTrue(self.mac.matching("set-key-partition-list"))

    # Replacing the search list, rather than adding to it, hides the login keychain.
    def test_existing_keychains_stay_in_the_search_list(self):
        self.create()
        [search] = self.mac.matching("list-keychains", "-s")
        self.assertIn(str(self.keychain), search)
        self.assertIn("/Users/runner/Library/Keychains/login.keychain-db", search)

    def test_name_is_masked_on_its_own_and_exported_for_later_steps(self):
        self.create()
        masks = [l for l in self.output.getvalue().splitlines() if l.startswith("::add-mask::")]
        for value in (IDENTITY, "Test Person", "TEAM123456"):
            self.assertIn(f"::add-mask::{value}", masks)
        unmasked = [l for l in self.output.getvalue().splitlines() if l not in masks]
        self.assertNotIn("Test Person", "\n".join(unmasked))
        self.assertEqual(
            self.github_env.read_text().splitlines(),
            [
                f"MACOS_SIGN_IDENTITY={IDENTITY}",
                "MACOS_SIGN_TEAM=TEAM123456",
                f"MACOS_SIGN_KEYCHAIN={self.keychain}",
            ],
        )

    def test_a_certificate_of_another_type_is_refused(self):
        self.mac.identities = f'  1) {"A" * 40} "Apple Distribution: Test Person (TEAM123456)"\n'
        with self.assertRaisesRegex(signing.SigningError, "Developer ID Application"):
            self.create()

    def test_failures_name_the_command_but_never_the_password(self):
        self.mac.fail["import"] = 1
        with self.assertRaises(signing.SigningError) as raised:
            self.create()
        self.assertIn("security import", str(raised.exception))
        self.assertNotIn("hunter2", str(raised.exception))
        self.assertFalse(self.mac.seen_files["import"][0].exists())

    def test_deleting_removes_the_keychain_and_tolerates_none(self):
        signing.delete_keychain(self.keychain, self.mac)
        self.assertEqual(self.mac.commands, [])
        self.keychain.touch()
        signing.delete_keychain(self.keychain, self.mac)
        self.assertEqual(self.mac.commands, [["security", "delete-keychain", str(self.keychain)]])


class SignToolsTest(SigningTest):
    def setUp(self):
        super().setUp()
        self.bin = self.root / "bin"
        self.ffmpeg = macho()
        self.archives = {
            "darwin-arm64/ffmpeg.zip": zip_bytes({"ffmpeg": self.ffmpeg}),
            "darwin-arm64/exiftool.zip": zip_bytes({"exiftool": b"#!/bin/bash\n", TEST_LIBRARY: macho(DYLIB)}),
            "windows-x64/exiftool.zip": zip_bytes({"exiftool.exe": b"MZ"}),
            "darwin-x64/ffmpeg.zip": zip_bytes({"ffmpeg": self.ffmpeg}),
        }
        bundles = []
        for name, data in self.archives.items():
            path = self.bin / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            platform, tool = name.removesuffix(".zip").split("/")
            bundles.append({"platform": platform, "tool": tool, "archive": name, "archiveSha256": sha256(data), "executable": tool})
            if tool == "ffmpeg":
                bundles[-1]["executableSha256"] = sha256(self.ffmpeg)
        bundles.append({"platform": "linux-x64", "tool": "exiftool", "archive": None})
        self.manifest = self.bin / "manifest.json"
        self.manifest.write_text(json.dumps({"schema": 1, "bundles": bundles}))

    def sign(self, platform="darwin-arm64"):
        signing.sign_tools(self.bin, platform, IDENTITY, "/kc", self.mac)

    def entry(self, platform="darwin-arm64", tool="ffmpeg", manifest=None):
        bundles = json.loads((manifest or self.manifest).read_text())["bundles"]
        return next(b for b in bundles if (b["platform"], b["tool"]) == (platform, tool))

    # Compose signs libraries inside jars but not a program zipped inside one, so FFmpeg
    # reached the installer unsigned, which Apple's notary service rejects.
    def test_ffmpeg_is_signed_with_hardened_runtime_and_timestamp(self):
        self.sign()
        [command] = self.mac.matching("--sign")
        for expected in ("--force", "--timestamp", "runtime", IDENTITY, "/kc"):
            self.assertIn(expected, command)
        with zipfile.ZipFile(self.bin / "darwin-arm64/ffmpeg.zip") as archive:
            self.assertEqual(archive.read("ffmpeg"), self.ffmpeg + b"SIGNED")
            self.assertEqual(archive.getinfo("ffmpeg").external_attr >> 16, 0o100755)

    def test_other_archives_are_left_byte_identical(self):
        self.sign()
        for name in ("windows-x64/exiftool.zip", "darwin-x64/ffmpeg.zip"):
            self.assertEqual((self.bin / name).read_bytes(), self.archives[name])

    def test_manifest_describes_the_signed_files_and_keeps_the_originals(self):
        self.sign()
        entry = self.entry()
        self.assertEqual(entry["archiveSha256"], sha256((self.bin / "darwin-arm64/ffmpeg.zip").read_bytes()))
        self.assertEqual(entry["executableSha256"], sha256(self.ffmpeg + b"SIGNED"))
        self.assertEqual(entry["unsignedArchiveSha256"], sha256(self.archives["darwin-arm64/ffmpeg.zip"]))
        self.assertEqual(entry["unsignedExecutableSha256"], sha256(self.ffmpeg))
        self.assertNotIn("unsignedArchiveSha256", self.entry("darwin-x64"))

    # ExifTool's own test data includes a decades-old Mac library. It is never run, but the
    # notary service inspects it like any other binary and refuses SDKs that old.
    def test_exiftool_sample_library_is_left_out_and_the_omission_recorded(self):
        self.sign()
        with zipfile.ZipFile(self.bin / "darwin-arm64/exiftool.zip") as archive:
            self.assertEqual(archive.namelist(), ["exiftool"])
        entry = self.entry(tool="exiftool")
        self.assertEqual(entry["omittedFiles"], [TEST_LIBRARY])
        self.assertEqual(entry["archiveSha256"], sha256((self.bin / "darwin-arm64/exiftool.zip").read_bytes()))
        self.assertEqual(entry["unsignedArchiveSha256"], sha256(self.archives["darwin-arm64/exiftool.zip"]))

    # Runs on the archives that really ship: a new unsignable binary in a tool update should
    # fail here, not in Apple's rejection of a release.
    def test_shipped_mac_archives_contain_only_known_binaries(self):
        shipped = Path(signing.__file__).parents[1] / "composeApp/src/desktopMain/resources/bin"
        found = {
            f"{path.parent.name}/{location.split('!', 1)[1]}"
            for path in shipped.glob("darwin-*/*.zip")
            for location, _ in signing.nested_binaries(path.read_bytes(), "zip")
        }
        platforms = ("darwin-arm64", "darwin-x64")
        self.assertEqual(found, {f"{p}/{name}" for p in platforms for name in ("ffmpeg", TEST_LIBRARY)})

    def test_an_archive_that_does_not_match_the_manifest_is_not_signed(self):
        (self.bin / "darwin-arm64/ffmpeg.zip").write_bytes(zip_bytes({"ffmpeg": macho(payload=b"evil")}))
        with self.assertRaisesRegex(signing.SigningError, "does not match"):
            self.sign()
        self.assertEqual(self.mac.commands, [])

    def test_finding_nothing_to_sign_is_an_error(self):
        with self.assertRaisesRegex(signing.SigningError, "nothing to sign"):
            self.sign("windows-x64")

    def signed_copy(self, platform):
        self.sign(platform)
        copy = self.root / f"{platform}.json"
        copy.write_text(self.manifest.read_text())
        return copy

    def test_published_manifest_combines_both_signed_architectures(self):
        base = self.root / "base.json"
        base.write_text(self.manifest.read_text())
        arm = self.signed_copy("darwin-arm64")
        self.manifest.write_text(base.read_text())
        intel = self.signed_copy("darwin-x64")
        merged = self.root / "merged.json"
        signing.merge_manifest(base, [arm, intel], merged)
        for platform, source in (("darwin-arm64", arm), ("darwin-x64", intel)):
            self.assertEqual(self.entry(platform, manifest=merged), self.entry(platform, manifest=source))
        self.assertEqual(len(json.loads(merged.read_text())["bundles"]), 5)

    def test_publishing_is_refused_when_an_architecture_was_not_signed(self):
        base = self.root / "base.json"
        base.write_text(self.manifest.read_text())
        arm = self.signed_copy("darwin-arm64")
        with self.assertRaisesRegex(signing.SigningError, "darwin-x64"):
            signing.merge_manifest(base, [arm], self.root / "merged.json")
        self.assertFalse((self.root / "merged.json").exists())


class VerifyAppTest(SigningTest):
    def setUp(self):
        super().setUp()
        self.app = self.root / "SnapVault.app"
        self.write("Contents/MacOS/SnapVault", macho())
        self.write("Contents/runtime/libjvm.dylib", macho(DYLIB))
        self.write("Contents/app/app.jar", zip_bytes({
            "A.class": JAVA_CLASS,
            "darwin/libzstd.dylib": macho(DYLIB),
            "bin/darwin-arm64/ffmpeg.zip": zip_bytes({"ffmpeg": macho()}),
        }))

    def write(self, name, data):
        path = self.app / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def verify(self):
        return signing.verify_app(self.app, "TEAM123456", self.mac)

    def test_every_binary_is_checked_including_a_zip_inside_a_jar(self):
        self.assertEqual(self.verify(), 4)
        self.assertEqual(len(self.mac.matching("-dvvv")), 4)
        self.assertTrue(self.mac.matching("--verify", "--deep", str(self.app)))

    def assert_refused(self, binary, old, new, message):
        self.mac.details_for[binary] = self.mac.details.replace(old, new)
        with self.assertRaisesRegex(signing.SigningError, message) as raised:
            self.verify()
        return str(raised.exception)

    def test_unsigned_nested_tool_is_refused_with_its_location(self):
        message = self.assert_refused("ffmpeg", self.mac.details, "Signature=adhoc\n", "Developer ID")
        self.assertIn("Contents/app/app.jar!bin/darwin-arm64/ffmpeg.zip!ffmpeg", message)

    def test_another_team_is_refused(self):
        self.assert_refused("ffmpeg", "TeamIdentifier=TEAM123456", "TeamIdentifier=OTHER", "team")

    def test_missing_secure_timestamp_is_refused(self):
        self.assert_refused("libzstd.dylib", "Timestamp=", "Signed Time=", "timestamp")

    def test_hardened_runtime_is_required_of_programs_but_not_libraries(self):
        plain = self.mac.details.replace("0x10000(runtime)", "0x0(none)")
        self.mac.details_for["libzstd.dylib"] = plain
        self.verify()
        self.assert_refused("ffmpeg", "0x10000(runtime)", "0x0(none)", "hardened runtime")

    def test_a_broken_signature_is_refused(self):
        self.mac.fail["--verify"] = 1
        with self.assertRaisesRegex(signing.SigningError, "invalid signature"):
            self.verify()

    # An app packaged without its tools would otherwise pass with nothing to complain about.
    def test_an_app_without_ffmpeg_is_refused(self):
        self.write("Contents/app/app.jar", zip_bytes({"A.class": JAVA_CLASS}))
        with self.assertRaisesRegex(signing.SigningError, "ffmpeg"):
            self.verify()


class PackagedToolsTest(SigningTest):
    def setUp(self):
        super().setUp()
        self.archive = zip_bytes({"ffmpeg": macho()})
        self.app = self.root / "SnapVault.app"
        self.app.mkdir()
        self.manifest = self.root / "manifest.json"
        self.manifest.write_text(json.dumps({"bundles": [
            {"platform": "darwin-arm64", "archive": "darwin-arm64/ffmpeg.zip", "archiveSha256": sha256(self.archive)},
            {"platform": "darwin-x64", "archive": "darwin-x64/ffmpeg.zip", "archiveSha256": "unused"},
        ]}))

    def verify(self, archive, platform="darwin-arm64"):
        (self.app / "app.jar").write_bytes(zip_bytes({"bin/darwin-arm64/ffmpeg.zip": archive}))
        signing.verify_packaged_tools(self.app, self.manifest, platform)

    def test_packaged_archive_must_be_the_one_in_the_manifest(self):
        self.verify(self.archive)
        with self.assertRaisesRegex(signing.SigningError, "darwin-arm64/ffmpeg.zip"):
            self.verify(zip_bytes({"ffmpeg": macho(payload=b"older, also signed")}))

    def test_missing_archive_is_refused(self):
        with self.assertRaisesRegex(signing.SigningError, "darwin-x64/ffmpeg.zip"):
            self.verify(self.archive, "darwin-x64")


class LicensedDmgTest(SigningTest):
    """The DMG embeds the license, so hdiutil will not mount it until someone answers Y."""

    def setUp(self):
        super().setUp()
        tools = self.root / "tools"
        tools.mkdir()
        self.tool(tools / "hdiutil", '''
            [ "$1" = attach ] || exit 0
            [ "$PAGER" = cat ] && read -r answer && [ "$answer" = Y ] || { echo "attach canceled" >&2; exit 1; }
            while [ "$1" != -mountpoint ]; do shift; done
            mkdir -p "$2/SnapVault.app/Contents/MacOS" "$2/SnapVault.app/Contents/runtime/Contents/Home/lib/server"
            touch "$2/SnapVault.app/Contents/MacOS/SnapVault" "$2/SnapVault.app/Contents/runtime/Contents/Home/lib/server/libjvm.dylib"''')
        self.tool(tools / "lipo", "echo arm64")
        patched = mock.patch.dict(os.environ, {"PATH": f"{tools}:{os.environ['PATH']}", "PAGER": "less"})
        patched.start()
        self.addCleanup(patched.stop)

    def tool(self, path, script):
        path.write_text("#!/bin/bash\n" + script)
        path.chmod(0o755)

    def test_architecture_check_mounts_it(self):
        script = Path(signing.__file__).parent / "verify-macos-arch.sh"
        result = subprocess.run(
            ["bash", script, "app.dmg", "arm64"], stdin=subprocess.DEVNULL, capture_output=True, text=True
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_signature_check_mounts_it(self):
        with self.assertRaisesRegex(signing.SigningError, "packaged tools do not match"):
            manifest = self.root / "manifest.json"
            manifest.write_text('{"bundles": []}')
            signing.verify_dmg("app.dmg", manifest, "darwin-arm64", "TEAM123456")


class NotarizeTest(SigningTest):
    def setUp(self):
        super().setUp()
        self.log = self.root / "log.json"
        self.env = {
            "APPLE_API_KEY_P8_BASE64": base64.b64encode(b"key bytes").decode(),
            "APPLE_API_KEY_ID": "KEYID",
            "APPLE_API_ISSUER_ID": "issuer",
        }
        self.pauses = []

    def notarize(self):
        signing.notarize("app.dmg", self.log, self.env, self.mac, self.pauses.append)

    def test_accepted_dmg_is_stapled_and_validated(self):
        self.notarize()
        self.assertTrue(self.mac.matching("submit", "--wait", "--timeout"))
        self.assertTrue(self.mac.matching("staple", "app.dmg"))
        self.assertTrue(self.mac.matching("stapler", "validate", "app.dmg"))
        self.assertTrue(self.log.exists())
        path, content, mode = self.mac.seen_files["--key"]
        self.assertEqual((content, mode), (b"key bytes", 0o600))
        self.assertFalse(path.exists())

    def test_rejection_saves_the_log_and_never_staples(self):
        self.mac.submission["status"] = "Invalid"
        with self.assertRaisesRegex(signing.SigningError, "Invalid"):
            self.notarize()
        self.assertTrue(self.log.exists())
        self.assertFalse(self.mac.matching("stapler"))

    def test_submission_failure_is_reported(self):
        self.mac.fail["submit"] = 1
        with self.assertRaisesRegex(signing.SigningError, "notarytool submit"):
            self.notarize()
        self.assertFalse(self.mac.seen_files["--key"][0].exists())

    # An ID and "Accepted" were once enough, even when the tool itself reported failure.
    def test_failed_submission_is_refused_even_if_it_printed_accepted(self):
        def run(args):
            result = self.mac(args)
            if "submit" in args:
                result.returncode = 1
            return result

        with self.assertRaisesRegex(signing.SigningError, "sub-1"):
            signing.notarize("app.dmg", self.log, self.env, run, self.pauses.append)
        self.assertFalse(self.mac.matching("stapler"))

    def test_accepted_build_without_its_log_is_refused(self):
        self.mac.fail["notarytool log"] = 2
        self.notarize()
        self.mac.commands.clear()
        self.mac.fail["notarytool log"] = 99
        with self.assertRaisesRegex(signing.SigningError, "notarytool log"):
            self.notarize()
        self.assertFalse(self.mac.matching("stapler"))
        self.assertIn("sub-1", self.output.getvalue())

    # With Gatekeeper off, spctl accepts everything and still exits zero.
    def test_gatekeeper_must_say_the_dmg_is_notarized(self):
        self.mac.assessment = "app.dmg: accepted\noverride=security disabled\n"
        with self.assertRaisesRegex(signing.SigningError, "Gatekeeper"):
            self.notarize()

    def test_missing_secret_is_refused_by_name(self):
        for name in list(self.env):
            with self.assertRaisesRegex(signing.SigningError, name):
                signing.notarize("app.dmg", self.log, {**self.env, name: ""}, self.mac, self.pauses.append)
        self.assertEqual(self.mac.commands, [])

    # Apple accepts a submission slightly before its ticket can be downloaded.
    def test_stapling_is_retried_but_not_forever(self):
        self.mac.fail["stapler staple"] = 2
        self.notarize()
        self.assertEqual(len(self.pauses), 2)
        self.mac.fail["stapler staple"] = 99
        with self.assertRaisesRegex(signing.SigningError, "stapler staple"):
            self.notarize()


if __name__ == "__main__":
    unittest.main()
