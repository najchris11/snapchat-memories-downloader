"""Sign, verify and notarize the macOS installers. Used by release.yml.

Compose's Gradle plugin signs the app, its Java runtime and the libraries inside its jars. It
does not look inside a zip that is itself inside a jar, which is where FFmpeg ships, so that
program stayed unsigned and Apple's notary service rejects unsigned programs wherever they
are nested. This module signs FFmpeg before packaging, checks every binary afterwards, and
submits the DMG with an App Store Connect API key (Compose supports only Apple ID passwords).

Setup and the required secrets are described in docs/CODE_SIGNING.md.
"""

import argparse
import base64
import binascii
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import struct
import subprocess
import sys
import tempfile
import time
import zipfile

THIN_MAGICS = (b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe")
FAT_MAGIC = b"\xca\xfe\xba\xbe"
MH_EXECUTE = 2
IDENTITY = re.compile(r'"(Developer ID Application: (.+) \(([A-Z0-9]+)\))"')
ATTEMPTS = 5
# Sample input for ExifTool's own test suite, never run. It is a Mac library built with an SDK
# older than the notary service accepts, so signing it would not be enough.
OMITTED = {"exiftool-dist/t/images/EXE.dylib"}


class SigningError(Exception):
    pass


def run_command(args):
    # hdiutil pages the license inside our DMG and then asks to accept it.
    return subprocess.run(
        [str(arg) for arg in args], capture_output=True, text=True,
        input="Y\n", env={**os.environ, "PAGER": "cat"},
    )


def checked(run, args):
    """Run a command, or fail naming only the tool: its arguments can hold passwords."""
    result = run(args)
    if result.returncode != 0:
        name = " ".join(str(arg) for arg in args[:3 if args[0] == "xcrun" else 2])
        raise SigningError(f"{name} failed: {(result.stderr or result.stdout).strip()}")
    return result


def retried(run, args, sleep):
    """For Apple's servers, which publish a log or ticket slightly after accepting a build."""
    for attempt in range(1, ATTEMPTS + 1):
        try:
            return checked(run, args)
        except SigningError:
            if attempt == ATTEMPTS:
                raise
            sleep(15 * attempt)


def required(env, *names):
    missing = [name for name in names if not env.get(name)]
    if missing:
        raise SigningError(f"missing {', '.join(missing)}. See docs/CODE_SIGNING.md.")
    return [env[name] for name in names]


@contextlib.contextmanager
def secret_file(encoded, name, suffix):
    """A base64 secret as a file only this user can read, removed afterwards."""
    try:
        data = base64.b64decode("".join(encoded.split()), validate=True)
    except binascii.Error:
        raise SigningError(f"{name} is not valid base64") from None
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / f"secret{suffix}"
        path.touch(mode=0o600)
        path.write_bytes(data)
        yield path


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def macho_filetype(data):
    """The Mach-O file type, or None when this is not a Mach-O binary."""
    if data[:4] in THIN_MAGICS and len(data) >= 16:
        return struct.unpack_from("<I", data, 12)[0]
    # Java class files share the universal binary magic, so also require the first
    # architecture's offset to point at a real Mach-O header.
    if data[:4] == FAT_MAGIC and len(data) >= 28:
        offset = struct.unpack_from(">I", data, 16)[0]
        return macho_filetype(data[offset:offset + 16])
    return None


def create_keychain(keychain, env, run=run_command):
    certificate, certificate_password = required(env, "MACOS_CERT_P12_BASE64", "MACOS_CERT_PASSWORD")
    password = secrets.token_urlsafe(32)
    print(f"::add-mask::{password}")
    checked(run, ["security", "create-keychain", "-p", password, keychain])
    checked(run, ["security", "set-keychain-settings", "-lut", "21600", keychain])
    checked(run, ["security", "unlock-keychain", "-p", password, keychain])
    with secret_file(certificate, "MACOS_CERT_P12_BASE64", ".p12") as p12:
        checked(run, ["security", "import", p12, "-k", keychain, "-f", "pkcs12",
                      "-P", certificate_password, "-T", "/usr/bin/codesign", "-T", "/usr/bin/security"])
    # Without this, codesign waits for someone to click "Allow".
    checked(run, ["security", "set-key-partition-list", "-S", "apple-tool:,apple:,codesign:",
                  "-s", "-k", password, keychain])
    current = checked(run, ["security", "list-keychains", "-d", "user"]).stdout
    checked(run, ["security", "list-keychains", "-d", "user", "-s", keychain, *re.findall(r'"(.+)"', current)])

    found = checked(run, ["security", "find-identity", "-v", "-p", "codesigning", keychain]).stdout
    identities = {match.groups() for match in IDENTITY.finditer(found)}
    if len(identities) != 1:
        raise SigningError(f"expected one valid Developer ID Application certificate, found {len(identities)}")
    [(identity, name, team)] = identities
    # The logs of a public repository are public, and tools also print the name by itself.
    for value in (identity, name, team):
        print(f"::add-mask::{value}")
    with open(env["GITHUB_ENV"], "a") as github_env:
        github_env.write(
            f"MACOS_SIGN_IDENTITY={identity}\nMACOS_SIGN_TEAM={team}\nMACOS_SIGN_KEYCHAIN={keychain}\n"
        )


def delete_keychain(keychain, run=run_command):
    if Path(keychain).exists():
        checked(run, ["security", "delete-keychain", keychain])


def codesign(path, identity, keychain, run, *options):
    checked(run, ["codesign", "--force", "--timestamp", *options, "--sign", identity, "--keychain", keychain, path])


def sign_archive(data, identity, keychain, run):
    """The archive with its Mach-O files signed, their new hashes by name, and what was left out."""
    signed = {}
    omitted = []
    output = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(data)) as source, zipfile.ZipFile(output, "w") as target:
        for info in source.infolist():
            if info.filename in OMITTED:
                omitted.append(info.filename)
                continue
            content = source.read(info)
            if macho_filetype(content) is not None:
                with tempfile.TemporaryDirectory() as directory:
                    name = Path(info.filename).name
                    binary = Path(directory) / name
                    binary.write_bytes(content)
                    binary.chmod(0o755)
                    codesign(binary, identity, keychain, run, "--options", "runtime",
                             "--identifier", f"com.najdev.snapvault.{name}")
                    content = binary.read_bytes()
                signed[info.filename] = sha256(content)
            target.writestr(info, content)
    return output.getvalue(), signed, omitted


def write_manifest(path, manifest):
    Path(path).write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")


def sign_tools(bin_dir, platform, identity, keychain, run=run_command):
    """Sign a platform's bundled tools in this checkout, updating their manifest entries."""
    manifest_path = Path(bin_dir) / "manifest.json"
    manifest = json.loads(manifest_path.read_text())
    count = 0
    for entry in manifest["bundles"]:
        if entry["platform"] != platform or not entry.get("archive"):
            continue
        path = Path(bin_dir) / entry["archive"]
        original = path.read_bytes()
        # Never put our signature on something other than the reviewed upstream build.
        if sha256(original) != entry["archiveSha256"]:
            raise SigningError(f"{entry['archive']} does not match its manifest hash")
        archive, signed, omitted = sign_archive(original, identity, keychain, run)
        if not signed and not omitted:
            continue
        path.write_bytes(archive)
        entry["unsignedArchiveSha256"] = entry["archiveSha256"]
        entry["archiveSha256"] = sha256(archive)
        if entry["executable"] in signed:
            entry["unsignedExecutableSha256"] = entry["executableSha256"]
            entry["executableSha256"] = signed[entry["executable"]]
        if omitted:
            entry["omittedFiles"] = omitted
        count += len(signed)
        print(f"{entry['archive']}: signed {signed and list(signed) or 'nothing'}, left out {omitted or 'nothing'}")
    if not count:
        raise SigningError(f"nothing to sign for {platform}")
    write_manifest(manifest_path, manifest)


def merge_manifest(base, signed_manifests, output):
    """The published manifest: each macOS build job signed only its own architecture."""
    manifest = json.loads(Path(base).read_text())
    signed = {}
    for path in signed_manifests:
        for entry in json.loads(Path(path).read_text())["bundles"]:
            if "unsignedArchiveSha256" in entry:
                signed[(entry["platform"], entry["tool"])] = entry
    missing = [
        entry["platform"] for entry in manifest["bundles"]
        if entry["platform"].startswith("darwin") and entry["tool"] == "ffmpeg"
        and (entry["platform"], "ffmpeg") not in signed
    ]
    if missing:
        raise SigningError(f"no signed FFmpeg was reported for {', '.join(missing)}")
    manifest["bundles"] = [
        signed.get((entry["platform"], entry["tool"]), entry) for entry in manifest["bundles"]
    ]
    write_manifest(output, manifest)


def nested_binaries(data, location):
    """Every Mach-O in a zip or jar, however deeply nested."""
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for info in archive.infolist():
            content = archive.read(info)
            where = f"{location}!{info.filename}"
            if macho_filetype(content) is not None:
                yield where, content
            elif content[:4] == b"PK\x03\x04":
                yield from nested_binaries(content, where)


def signature_problems(path, is_program, team, run):
    if run(["codesign", "--verify", "--strict", path]).returncode != 0:
        return ["invalid signature"]
    details = run(["codesign", "-dvvv", path]).stderr
    problems = []
    if "Authority=Developer ID Application: " not in details:
        problems.append("not signed with a Developer ID certificate")
    if f"TeamIdentifier={team}\n" not in details + "\n":
        problems.append("signed by another team")
    if not re.search(r"^Timestamp=", details, re.M):
        problems.append("no secure timestamp")
    if is_program and not re.search(r"flags=\S*\([^)]*\bruntime\b", details):
        problems.append("hardened runtime is off")
    return problems


def verify_app(app, team, run=run_command):
    """Check what the notary service checks, with the exact location of anything wrong."""
    app = Path(app)
    problems = []
    locations = []

    def check(location, path, data):
        locations.append(location)
        found = signature_problems(path, macho_filetype(data) == MH_EXECUTE, team, run)
        problems.extend(f"{location}: {problem}" for problem in found)

    for path in sorted(app.rglob("*")):
        if path.is_symlink() or not path.is_file():
            continue
        data = path.read_bytes()
        location = str(path.relative_to(app))
        if macho_filetype(data) is not None:
            check(location, path, data)
        elif data[:4] == b"PK\x03\x04":
            for nested, content in nested_binaries(data, location):
                with tempfile.TemporaryDirectory() as directory:
                    copy = Path(directory) / Path(nested.rsplit("!", 1)[1]).name
                    copy.write_bytes(content)
                    check(nested, copy, content)
    if not any(location.endswith("ffmpeg.zip!ffmpeg") for location in locations):
        problems.append("the bundled ffmpeg was not found")
    if run(["codesign", "--verify", "--deep", "--strict", app]).returncode != 0:
        problems.append("the app bundle has an invalid signature")
    if problems:
        raise SigningError("signature check failed:\n  " + "\n  ".join(problems))
    print(f"{len(locations)} binaries are signed and ready for notarization")
    return len(locations)


def verify_packaged_tools(app, manifest, platform):
    """Check that the archives inside the app are the ones the manifest describes."""
    expected = {
        f"bin/{entry['archive']}": entry["archiveSha256"]
        for entry in json.loads(Path(manifest).read_text())["bundles"]
        if entry["platform"] == platform and entry.get("archive")
    }
    packaged = {}
    for path in Path(app).rglob("*.jar"):
        with zipfile.ZipFile(path) as jar:
            for name in expected.keys() & set(jar.namelist()):
                packaged[name] = sha256(jar.read(name))
    wrong = [name for name, digest in expected.items() if packaged.get(name) != digest]
    if wrong or not expected:
        raise SigningError(f"packaged tools do not match the manifest: {', '.join(wrong) or platform}")


def verify_dmg(dmg, manifest, platform, team, run=run_command):
    with tempfile.TemporaryDirectory() as mount:
        checked(run, ["hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", mount, dmg])
        try:
            apps = list(Path(mount).glob("*.app"))
            if len(apps) != 1:
                raise SigningError(f"expected one app in {dmg}, found {len(apps)}")
            verify_packaged_tools(apps[0], manifest, platform)
            return verify_app(apps[0], team, run)
        finally:
            run(["hdiutil", "detach", "-quiet", mount])


def notarize(dmg, log, env, run=run_command, sleep=time.sleep):
    key, key_id, issuer = required(
        env, "APPLE_API_KEY_P8_BASE64", "APPLE_API_KEY_ID", "APPLE_API_ISSUER_ID"
    )
    with secret_file(key, "APPLE_API_KEY_P8_BASE64", ".p8") as key_file:
        auth = ["--key", key_file, "--key-id", key_id, "--issuer", issuer]
        result = run(["xcrun", "notarytool", "submit", dmg, *auth,
                      "--wait", "--timeout", "60m", "--output-format", "json"])
        try:
            submission = json.loads(result.stdout)
        except json.JSONDecodeError:
            submission = {}
        if not submission.get("id"):
            raise SigningError(f"notarytool submit failed: {(result.stderr or result.stdout).strip()}")
        print(f"notarization submission {submission['id']}: {submission.get('status', 'unknown')}")
        # The status alone never says which file was refused, so fetch the log either way.
        log_error = None
        try:
            retried(run, ["xcrun", "notarytool", "log", submission["id"], *auth, log], sleep)
        except SigningError as error:
            log_error = error
    if result.returncode != 0 or submission.get("status") != "Accepted":
        details = Path(log).read_text() if Path(log).exists() else ""
        raise SigningError(
            f"notarization {submission['id']} ended as {submission.get('status', 'unknown')}\n{details}"
        )
    # An accepted build can still carry warnings, and they are only in the log.
    if log_error:
        raise log_error
    retried(run, ["xcrun", "stapler", "staple", dmg], sleep)
    checked(run, ["xcrun", "stapler", "validate", dmg])
    # The exit status is also zero when Gatekeeper is switched off, so read the reason.
    assessed = checked(run, ["spctl", "--assess", "--type", "open", "--context",
                             "context:primary-signature", "--verbose", dmg])
    if "source=Notarized Developer ID" not in assessed.stdout + assessed.stderr:
        raise SigningError("Gatekeeper does not report the DMG as notarized")
    print("notarized and stapled")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("keychain-create", "keychain-delete"):
        commands.add_parser(name).add_argument("keychain")
    tools = commands.add_parser("sign-tools")
    tools.add_argument("bin_dir")
    tools.add_argument("platform")
    commands.add_parser("sign-dmg").add_argument("dmg")
    verify = commands.add_parser("verify")
    for name in ("dmg", "manifest", "platform"):
        verify.add_argument(name)
    submit = commands.add_parser("notarize")
    submit.add_argument("dmg")
    submit.add_argument("--log", required=True)
    merge = commands.add_parser("merge-manifest")
    merge.add_argument("base")
    merge.add_argument("signed", nargs="+")
    merge.add_argument("--output", required=True)
    args = parser.parse_args(argv)
    env = os.environ

    try:
        if args.command == "keychain-create":
            create_keychain(args.keychain, env)
        elif args.command == "keychain-delete":
            delete_keychain(args.keychain)
        elif args.command == "sign-tools":
            identity, keychain = required(env, "MACOS_SIGN_IDENTITY", "MACOS_SIGN_KEYCHAIN")
            sign_tools(args.bin_dir, args.platform, identity, keychain)
        elif args.command == "sign-dmg":
            identity, keychain = required(env, "MACOS_SIGN_IDENTITY", "MACOS_SIGN_KEYCHAIN")
            codesign(args.dmg, identity, keychain, run_command)
        elif args.command == "verify":
            verify_dmg(args.dmg, args.manifest, args.platform, *required(env, "MACOS_SIGN_TEAM"))
        elif args.command == "notarize":
            notarize(args.dmg, args.log, env)
        else:
            merge_manifest(args.base, args.signed, args.output)
    except SigningError as error:
        print(f"::error::{str(error).splitlines()[0]}")
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
