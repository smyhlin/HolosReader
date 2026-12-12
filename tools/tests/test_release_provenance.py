import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


GUARD = Path(__file__).resolve().parents[2] / "scripts" / "verify_release_provenance.sh"
HELPERS = Path(__file__).resolve().parents[1] / "release_provenance.sh"
REPOSITORY = "fixture/reader"
TAG = "v6.1.0"
RELEASE_ID = 42
ASSET_NAMES = [f"HolosReader-{TAG}-{abi}.apk" for abi in ("arm64-v8a", "universal")]

# Only GitHub's transport is substituted. Git, package parsing and APK signing/verification are real.
TRANSPORT = r'''
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys

state_file = Path(os.environ['RELEASE_FIXTURE'])
remote = state_file.parent / 'remote'
state = json.loads(state_file.read_text())
args = sys.argv[1:]
base = 'repos/fixture/reader/releases'
if Path(sys.argv[0]).name == 'gh':
    if args == ['api', '--paginate', f'{base}?per_page=100']:
        print('[]')  # exercise a matching release on a subsequent API page
        result = [state['release']] if state['release'] else []
    elif args == ['api', '--paginate', f'{base}/42/assets?per_page=100']:
        print(json.dumps(state['assets'][:2]))
        result = state['assets'][2:]
    elif args[:3] == ['api', '-H', 'Accept: application/octet-stream']:
        asset = next(a for a in state['assets'] if args[3] == f"{base}/assets/{a['id']}")
        sys.stdout.buffer.write((remote / asset['name']).read_bytes())
        sys.exit(0)
    elif args == ['api', '-X', 'POST', base, '--input', '-'] and not state['release']:
        payload = json.load(sys.stdin)
        assert payload['draft'] is True
        assert payload['target_commitish'] == state['expected_sha']
        assert payload['tag_name'] == 'v6.1.0'
        assert 'User-facing release note' in payload['body']
        assert 'Older release note' not in payload['body']
        result = state['release'] = {
            **payload, 'id': 42, 'published_at': None,
            'upload_url': 'https://uploads.github.com/' + base + '/42/assets{?name,label}',
        }
        state['mutations'].append('create')
    elif args == ['api', f'{base}/42']:
        result = state['release']
    else:
        raise AssertionError(args)
else:
    assert state['release']['draft'] is True
    file = Path(args[args.index('--data-binary') + 1][1:])
    assert args[-1] == f'https://uploads.github.com/{base}/42/assets?name={file.name}'
    assert file.name not in [asset['name'] for asset in state['assets']]
    shutil.copyfile(file, remote / file.name)
    result = {'id': 100 + len(state['assets']), 'name': file.name, 'state': 'uploaded',
              'digest': 'sha256:' + hashlib.sha256(file.read_bytes()).hexdigest()}
    state['assets'].append(result)
    state['mutations'].append(file.name)
state_file.write_text(json.dumps(state))
print(json.dumps(result))
'''


class ReleaseProvenanceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.fixtures = Path(tmp.name)
        sdk = Path(os.environ["ANDROID_HOME"])
        tools = subprocess.check_output(
            ["bash", "-euc", 'source "$1"; release_build_tools', "bash", HELPERS], text=True
        ).strip()
        if not tools:
            raise RuntimeError("no complete stable Android Build Tools found")
        cls.tools = Path(tools)
        cls.android_jar = sdk / "platforms/android-35/android.jar"
        cls.keystore = cls.fixtures / "test.p12"
        key = ["-keystore", cls.keystore, "-alias", "reader", "-storepass", "test-only"]
        subprocess.run(["keytool", "-genkeypair", *key, "-keyalg", "EC", "-dname", "CN=Reader Fixture"],
                       check=True, capture_output=True)
        certificate = subprocess.check_output(["keytool", "-exportcert", *key])
        cls.fingerprint = hashlib.sha256(certificate).hexdigest()

    @classmethod
    def apk(cls, label, *, package="com.holos.reader", version="6.1.0", code=18, signed=True):
        # Cache tiny, manifest-only APKs across the isolated repositories.
        apk = cls.fixtures / f"{label}.apk"
        if not apk.exists():
            manifest = cls.fixtures / "AndroidManifest.xml"
            manifest.write_text(
                f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}" '
                f'android:versionCode="{code}" android:versionName="{version}">'
                '<uses-sdk android:minSdkVersion="29" android:targetSdkVersion="35"/>'
                f'<application android:hasCode="false" android:label="{label}"/></manifest>'
            )
            subprocess.run([cls.tools / "aapt2", "link", "-I", cls.android_jar, "--manifest", manifest,
                            "-o", apk], check=True)
            if signed:
                subprocess.run([cls.tools / "apksigner", "sign", "--ks", cls.keystore,
                                "--ks-pass", "pass:test-only", apk], check=True)
        return apk

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.repo = root / "repo"
        self.repo.mkdir()
        self.assets = root / "artifacts"
        self.assets.mkdir()
        self.remote = root / "remote"
        self.remote.mkdir()
        self.output = root / "output"
        self.state_file = root / "api.json"
        executable = root / "transport"
        executable.write_text(f"#!{sys.executable}\n" + TRANSPORT)
        executable.chmod(0o700)
        for command in ("gh", "curl"):
            (root / command).symlink_to(executable)
        self.env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}", GH_TOKEN="fixture-only",
                        GITHUB_REPOSITORY=REPOSITORY, RELEASE_FIXTURE=str(self.state_file),
                        GITHUB_OUTPUT=str(self.output), RELEASE_CERT_SHA256=self.fingerprint,
                        GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                        GIT_AUTHOR_NAME="Fixture", GIT_AUTHOR_EMAIL="fixture@example.invalid",
                        GIT_COMMITTER_NAME="Fixture", GIT_COMMITTER_EMAIL="fixture@example.invalid")
        self.git("init", "-q", "-b", "main")
        self.git("remote", "add", "origin", str(self.repo))
        (self.repo / "app").mkdir()
        (self.repo / "CHANGELOG.md").write_text(
            "# Changelog\n\n## v6.1.0\n\nUser-facing release note\n\n## v6.0.1\n\nOlder release note\n"
        )
        self.old_sha = self.commit_version("6.0.1", 17)
        self.git("tag", "-am", "published legacy version", "v6.0.1", self.old_sha)
        self.sha = self.commit_version("6.1.0", 18)
        self.save_state(release=None)

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, env=self.env, text=True).strip()

    def commit_version(self, version, code):
        (self.repo / "app/build.gradle.kts").write_text(f'    versionName = "{version}"\n    versionCode = {code}\n')
        self.git("add", ".")
        self.git("commit", "-qm", version)
        return self.git("rev-parse", "HEAD")

    def save_state(self, *, release, assets=None, mutations=None):
        self.state_file.write_text(json.dumps({
            "release": release, "assets": assets or [], "mutations": mutations or [], "expected_sha": self.sha,
        }))

    def state(self):
        return json.loads(self.state_file.read_text())

    def release(self, *, draft, sha):
        return {"id": RELEASE_ID, "tag_name": TAG, "target_commitish": sha, "draft": draft,
                "published_at": None if draft else "2026-01-01T00:00:00Z"}

    def run_guard(self, *, version="6.1.0", ref="refs/heads/main", sha=None, stage=False, error=None):
        args = ["bash", str(GUARD), version, ref, sha or self.sha, "--github"]
        if stage:
            args.append(str(self.assets))
        self.output.write_text("")
        result = subprocess.run(args, cwd=self.repo, env=self.env, capture_output=True, text=True, timeout=30)
        if error is None:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(error, result.stderr)
            self.assertEqual(self.output.read_text(), "")
        return result.stdout

    def stage_apks(self):
        for name in ASSET_NAMES:
            shutil.copyfile(self.apk(name), self.assets / name)

    def replace_remote(self, name, data):
        (self.remote / name).write_bytes(data)
        state = self.state()
        asset = next(a for a in state["assets"] if a["name"] == name)
        asset["digest"] = "sha256:" + hashlib.sha256(data).hexdigest()
        self.state_file.write_text(json.dumps(state))

    def replace_remote_apk(self, apk):
        # Keep the entire checksum chain valid: only the Android checks can reject this candidate.
        self.replace_remote(ASSET_NAMES[1], apk.read_bytes())
        hashes = {name: hashlib.sha256((self.remote / name).read_bytes()).hexdigest() for name in ASSET_NAMES}
        sums = "".join(f"{value}  {name}\n" for name, value in hashes.items()).encode()
        self.replace_remote("SHA256SUMS", sums)
        source = json.loads((self.remote / "SOURCE.json").read_text())
        source["sha256"] = {**hashes, "SHA256SUMS": hashlib.sha256(sums).hexdigest()}
        self.replace_remote("SOURCE.json", json.dumps(source).encode())

    def reject_read_only(self, error):
        original = self.state()
        self.run_guard(error=error)
        self.assertEqual(self.state(), original)

    def test_rejects_non_main_wrong_sha_and_dirty_source(self):
        self.run_guard(ref="refs/heads/dev", error="release build disallowed")
        self.run_guard(sha=self.old_sha, error="checkout HEAD does not match")
        self.run_guard(version="6.9.0", error="versionName differs")
        (self.repo / "app/build.gradle.kts").write_text('versionCode = 123\n')
        self.run_guard(error="tracked checkout differs")
        self.assertEqual(self.state()["mutations"], [])

    def test_rejects_superseded_main_and_foreign_tag(self):
        self.git("tag", "-am", "foreign source", TAG, self.old_sha)
        self.run_guard(error="existing tag")
        self.git("tag", "-d", TAG)
        self.git("checkout", "-q", "--detach", self.sha)
        self.git("update-ref", "refs/heads/main", self.old_sha, self.sha)
        self.run_guard(error="not the current origin/main tip")
        self.assertEqual(self.state()["mutations"], [])

    def test_rejects_reused_version_or_code(self):
        self.git("checkout", "-q", "--detach", self.old_sha)
        self.git("update-ref", "refs/heads/main", self.old_sha, self.sha)
        self.run_guard(version="6.0.1", sha=self.old_sha, error="must be newer than v6.0.1")
        self.git("checkout", "-q", "main")
        bad_sha = self.commit_version("6.1.0", 17)
        self.run_guard(sha=bad_sha, error="must exceed 17 (v6.0.1)")
        self.git("tag", "-am", "new source-pinned version", TAG, self.sha)
        next_sha = self.commit_version("6.2.0", 18)
        self.run_guard(version="6.2.0", sha=next_sha, error="must exceed 18 (v6.1.0)")

    def test_published_and_wrong_source_drafts_are_read_only(self):
        self.git("tag", "-am", "matching source", TAG, self.sha)
        for draft, sha in ((False, self.sha), (True, self.old_sha)):
            with self.subTest(draft=draft):
                self.save_state(release=self.release(draft=draft, sha=sha))
                self.run_guard(stage=True, error="already exists and is published or targets a different commit")
                self.assertEqual(self.state()["mutations"], [])
        self.assertEqual(list(self.assets.iterdir()), [])

    def test_only_creates_draft_and_retries_are_read_only(self):
        self.run_guard()
        self.assertEqual(self.output.read_text(), "needs_build=true\n")
        self.assertEqual(self.state()["mutations"], [])
        self.stage_apks()
        self.run_guard(stage=True)
        original = self.state()
        self.assertEqual(original["mutations"], ["create", *ASSET_NAMES, "SHA256SUMS", "SOURCE.json"])
        self.assertTrue(original["release"]["draft"])
        self.assertEqual(self.git("tag", "--list", TAG), "")
        expected_hashes = {name: hashlib.sha256((self.assets / name).read_bytes()).hexdigest()
                           for name in [*ASSET_NAMES, "SHA256SUMS"]}
        self.assertEqual(json.loads((self.assets / "SOURCE.json").read_text()), {
            "tag": TAG, "commit": self.sha, "versionName": "6.1.0", "versionCode": 18, "sha256": expected_hashes,
        })
        self.assertEqual((self.assets / "SHA256SUMS").read_text(),
                         "".join(f"{expected_hashes[name]}  {name}\n" for name in ASSET_NAMES))
        # Ordinary retry: no local build directory. Late race: independently signed output exists.
        shutil.rmtree(self.assets)
        self.run_guard()
        self.assertEqual(self.output.read_text(), "needs_build=false\n")
        self.assertEqual(self.state(), original)
        self.assets.mkdir()
        self.stage_apks()
        shutil.copyfile(self.apk("rebuilt"), self.assets / ASSET_NAMES[0])
        self.assertNotEqual((self.assets / ASSET_NAMES[0]).read_bytes(), (self.remote / ASSET_NAMES[0]).read_bytes())
        self.run_guard(stage=True)
        self.assertEqual(self.state(), original)
        self.assertFalse((self.assets / "SOURCE.json").exists())

    def test_retry_rejects_inconsistent_source_checksums_and_github_digests(self):
        self.stage_apks()
        self.run_guard(stage=True)
        original = self.state()
        for name in [*ASSET_NAMES, "SHA256SUMS", "SOURCE.json"]:
            with self.subTest(digest=name):
                state = json.loads(json.dumps(original))
                next(a for a in state["assets"] if a["name"] == name)["digest"] = "sha256:" + "0" * 64
                self.state_file.write_text(json.dumps(state))
                self.reject_read_only("differ from GitHub asset digests")
        self.state_file.write_text(json.dumps(original))
        source = json.loads((self.remote / "SOURCE.json").read_text())
        for field, value in [("tag", "v6.1.1"), ("commit", self.old_sha), ("versionName", "6.1.1"),
                             ("versionCode", 19), ("sha256", {**source["sha256"], ASSET_NAMES[0]: "0" * 64})]:
            with self.subTest(field=field):
                self.replace_remote("SOURCE.json", json.dumps({**source, field: value}).encode())
                self.reject_read_only("staged SOURCE.json")
        self.replace_remote("SOURCE.json", (self.assets / "SOURCE.json").read_bytes())
        self.replace_remote("SHA256SUMS", (self.assets / "SHA256SUMS").read_bytes().splitlines(True)[0])
        self.reject_read_only("staged SHA256SUMS")

    def test_retry_rejects_missing_or_invalid_upload_metadata(self):
        self.stage_apks()
        self.run_guard(stage=True)
        original = self.state()
        for field, value in [("name", ASSET_NAMES[1]), ("name", "extra.apk"), ("id", None),
                             ("state", "starter"), ("digest", None)]:
            with self.subTest(field=field, value=value):
                state = json.loads(json.dumps(original))
                state["assets"][0][field] = value
                self.state_file.write_text(json.dumps(state))
                self.reject_read_only("draft asset")

    def test_requires_one_recognized_signer_certificate_digest(self):
        digest = f"certificate SHA-256 digest: {self.fingerprint}"
        legacy = f"Signer #1 {digest}"
        current = f"V3.0 Signer: {digest}"
        command = ["bash", "-euc", 'source "$1"; release_signer_digest', "bash", HELPERS]
        for line in (legacy, current, f"V2 Signer: {digest}"):
            with self.subTest(valid=line):
                self.assertEqual(subprocess.check_output(command, input=line + "\n", text=True).strip(),
                                 self.fingerprint)
        for output in ("", "Signer #1 certificate SHA-1 digest: abc", current[:-1],
                       f"Source Stamp {digest}", f"{legacy}\nSigner #2 {digest}",
                       f"{current}\n{current}", f"{current}\nV2 Signer #2: {digest}"):
            with self.subTest(invalid=output):
                result = subprocess.run(command, input=output + "\n", text=True, capture_output=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")

    def test_signature_and_package_checks_apply_before_creation_and_on_retry(self):
        self.stage_apks()
        self.env["RELEASE_CERT_SHA256"] = "0" * 64
        self.run_guard(stage=True, error="unexpected APK signer")
        self.assertEqual(self.state()["mutations"], [])
        self.env["RELEASE_CERT_SHA256"] = self.fingerprint
        candidates = [
            (self.apk("unsigned", signed=False), "invalid APK signature"),
            (self.apk("wrong-package", package="com.holos.other"), "unexpected APK package"),
            (self.apk("wrong-name", version="6.1.1"), "unexpected APK package"),
            (self.apk("wrong-code", code=19), "unexpected APK package"),
        ]
        for apk, error in candidates:
            with self.subTest(new=apk.name):
                shutil.copyfile(apk, self.assets / ASSET_NAMES[1])
                self.run_guard(stage=True, error=error)
                self.assertEqual(self.state()["mutations"], [])
        self.stage_apks()
        self.run_guard(stage=True)
        self.env["RELEASE_CERT_SHA256"] = "0" * 64
        self.reject_read_only("unexpected APK signer")
        self.env["RELEASE_CERT_SHA256"] = self.fingerprint
        for apk, error in candidates:
            with self.subTest(staged=apk.name):
                self.replace_remote_apk(apk)
                self.reject_read_only(error)

    def test_another_versioned_draft_blocks_new_drafts(self):
        release = self.release(draft=True, sha=self.old_sha)
        release["tag_name"] = "v6.0.2"
        self.save_state(release=release)
        self.run_guard(stage=True, error="another versioned draft is still open")
        self.assertEqual(self.state()["mutations"], [])

    def test_incomplete_existing_draft_is_left_untouched(self):
        self.save_state(release=self.release(draft=True, sha=self.sha))
        self.stage_apks()
        self.run_guard(stage=True, error="incomplete or unexpected draft asset set")
        self.assertEqual(self.state()["mutations"], [])


if __name__ == "__main__":
    unittest.main()
