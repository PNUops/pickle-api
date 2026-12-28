#!/usr/bin/env python3
"""Exercise candidate admission and packaging without network or credentials."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

SPEC = importlib.util.spec_from_file_location('candidate', Path(__file__).with_name('prepare-development-candidate.py'))
CANDIDATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CANDIDATE)


class CandidateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='pickle-api-candidate-test-')
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / 'source'
        self.root.mkdir()
        (self.root / 'contract').mkdir()
        (self.root / 'contract/openapi.yaml').write_text('openapi: 3.1.0\n')
        env = {key: value for key, value in os.environ.items() if not key.startswith('GIT_')}
        self.git_env = env
        self.git('init', '-q')
        self.git('add', 'contract/openapi.yaml')
        self.git('-c', 'user.name=Candidate Test', '-c', 'user.email=test@example.invalid',
                 '-c', 'core.hooksPath=/dev/null', 'commit', '-qm', 'test fixture')
        commit = self.git('rev-parse', 'HEAD').strip()
        self.env = {'GITHUB_SHA': commit, 'GITHUB_REPOSITORY': CANDIDATE.REPOSITORY,
                    'GITHUB_EVENT_NAME': 'push', 'GITHUB_REF': 'refs/heads/develop',
                    'GITHUB_RUN_ID': '123', 'GITHUB_RUN_ATTEMPT': '2',
                    'GITHUB_WORKFLOW_REF': f'{CANDIDATE.REPOSITORY}/{CANDIDATE.WORKFLOW}@refs/heads/develop',
                    'GITHUB_WORKFLOW_SHA': commit, 'CANDIDATE_VERIFY_OUTCOME': 'success'}
        (self.root / 'target').mkdir()
        self.jar = self.root / 'target/pickle-api-test.jar'
        with zipfile.ZipFile(self.jar, 'w') as archive:
            archive.writestr('META-INF/MANIFEST.MF', 'Main-Class: example.Test\n')
            archive.writestr('BOOT-INF/classes/application.yaml', 'fixture: true\n')
        self.output = Path(self.tmp.name) / 'candidate'

    def git(self, *args):
        return subprocess.check_output(['git', *args], cwd=self.root, env=self.git_env, text=True)

    def prepare(self):
        return CANDIDATE.prepare(self.root, self.output, self.env)

    def test_preserves_verified_bytes_and_preflight_package_fields(self):
        result = self.prepare()
        self.assertEqual(self.jar.read_bytes(), (self.output / 'artifact.jar').read_bytes())
        self.assertEqual(set(result['package']), {'repository', 'run_id', 'run_attempt', 'source_sha',
                         'target', 'build_target', 'filename', 'file_sha256', 'file_size'})
        self.assertEqual(result['package']['run_attempt'], 2)
        self.assertEqual(result['package']['file_sha256'], CANDIDATE.sha256(self.jar))
        self.assertFalse(result['deployment_authorized'])
        self.assertNotIn('conclusion', result)
        self.assertNotIn('allowed_commits', result)
        self.assertEqual(set(path.name for path in self.output.iterdir()), {'artifact.jar', 'provenance.json'})
        self.assertEqual(json.loads((self.output / 'provenance.json').read_text()), result)

    def test_refuses_noncanonical_or_unsuccessful_context(self):
        for key, value in [('GITHUB_EVENT_NAME', 'pull_request'), ('GITHUB_EVENT_NAME', 'workflow_dispatch'),
                           ('GITHUB_REF', 'refs/heads/main'), ('GITHUB_REPOSITORY', 'example/fork'),
                           ('CANDIDATE_VERIFY_OUTCOME', 'failure'), ('GITHUB_RUN_ATTEMPT', '0'),
                           ('GITHUB_RUN_ID', '123\n'), ('GITHUB_WORKFLOW_SHA', 'a' * 40),
                           ('GITHUB_WORKFLOW_REF', 'other/workflow'), ('GITHUB_SHA', 'a' * 40)]:
            with self.subTest(key=key, value=value):
                env = self.env | {key: value}
                with self.assertRaises(ValueError):
                    CANDIDATE.prepare(self.root, self.output, env)
                self.assertFalse(self.output.exists())

    def test_refuses_changed_source(self):
        (self.root / 'contract/openapi.yaml').write_text('changed\n')
        with self.assertRaises(ValueError):
            self.prepare()

    def test_refuses_missing_or_ambiguous_jar(self):
        self.jar.unlink()
        with self.assertRaises(ValueError):
            self.prepare()
        self.jar.write_bytes(b'fixture')
        self.jar.with_name('pickle-api-other.jar').write_bytes(b'fixture')
        with self.assertRaises(ValueError):
            self.prepare()

    def test_refuses_non_boot_jar(self):
        self.jar.write_bytes(b'not a jar')
        with self.assertRaises(zipfile.BadZipFile):
            self.prepare()

    def test_refuses_linked_artifact(self):
        linked = self.jar.with_suffix('.original')
        self.jar.rename(linked)
        self.jar.symlink_to(linked)
        with self.assertRaises(ValueError):
            self.prepare()
        self.jar.unlink()
        os.link(linked, self.jar)
        with self.assertRaises(ValueError):
            self.prepare()

    def test_preserves_existing_output(self):
        self.output.mkdir()
        (self.output / 'keep').write_text('existing')
        with self.assertRaises(FileExistsError):
            self.prepare()
        self.assertEqual((self.output / 'keep').read_text(), 'existing')


if __name__ == '__main__':
    unittest.main()
