import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


GUARD = Path(__file__).resolve().parents[2] / "scripts" / "verify_release_provenance.sh"
REPOSITORY = "fixture/reader"
TAG = "v6.1.0"
RELEASE_ID = 42
ASSET_NAMES = [f"HolosReader-{TAG}-{abi}.apk" for abi in ("arm64-v8a", "universal")]

# Only GitHub's transport is substituted. Git refs, the checker, and file hashes are real.
TRANSPORT = r'''
import hashlib
import json
import os
from pathlib import Path
import sys

state_file = Path(os.environ['RELEASE_FIXTURE'])
state = json.loads(state_file.read_text())
args = sys.argv[1:]
base = 'repos/fixture/reader/releases'
if Path(sys.argv[0]).name == 'gh':
    if args == ['api', '--paginate', f'{base}?per_page=100']:
        print('[]')  # exercise a matching release on a subsequent API page
        result = [state['release']] if state['release'] else []
    elif args == ['api', '--paginate', f'{base}/42/assets?per_page=100']:
        result = state['assets']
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
    result = {'name': file.name, 'state': 'uploaded',
              'digest': 'sha256:' + hashlib.sha256(file.read_bytes()).hexdigest()}
    state['assets'].append(result)
    state['mutations'].append(file.name)
state_file.write_text(json.dumps(state))
print(json.dumps(result))
'''


class ReleaseProvenanceTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.repo = root / "repo"
        self.repo.mkdir()
        self.assets = root / "artifacts"
        self.assets.mkdir()
        self.state_file = root / "api.json"
        executable = root / "transport"
        executable.write_text(f"#!{sys.executable}\n" + TRANSPORT)
        executable.chmod(0o700)
        for command in ("gh", "curl"):
            (root / command).symlink_to(executable)
        self.env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}", GH_TOKEN="fixture-only",
                        GITHUB_REPOSITORY=REPOSITORY, RELEASE_FIXTURE=str(self.state_file),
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
        result = subprocess.run(args, cwd=self.repo, env=self.env, capture_output=True, text=True, timeout=10)
        if error is None:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(error, result.stderr)
        return result.stdout

    def stage_apks(self):
        for name in ASSET_NAMES:
            (self.assets / name).write_bytes(f"synthetic candidate for {name}".encode())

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
        self.run_guard(stage=True)
        self.assertEqual(self.state(), original)
        (self.assets / ASSET_NAMES[0]).write_bytes(b"different candidate")
        self.run_guard(stage=True, error="draft asset differs")
        self.assertEqual(self.state(), original)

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
