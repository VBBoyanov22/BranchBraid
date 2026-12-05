"""Independent Git and source-mapping acceptance tests using synthetic repositories."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from indexer.snapshot import build_snapshot


class IndexContract(unittest.TestCase):
    def snapshot(self, files):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            git = lambda *args: subprocess.check_output(['git', '-C', directory, *args], text=True).strip()
            git('init', '-q')
            for name, data in files.items():
                file = repo / name
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(data)
            git('add', '.')
            git('-c', 'user.name=Audit', '-c', 'user.email=audit@example.test', '-c', 'commit.gpgsign=false', 'commit', '--allow-empty', '-qm', 'Fixture')
            return build_snapshot(repo, git('rev-parse', 'HEAD'))

    def test_sibling_from_import_points_to_module(self):
        result = self.snapshot({'pkg/__init__.py': b'', 'pkg/sibling.py': b'def run(): pass\n', 'pkg/client.py': b'from . import sibling\nsibling.run()\n'})
        targets = {edge['target'] for edge in result['edges'] if edge['source'] == 'pkg/client.py'}
        self.assertIn('pkg/sibling.py', targets)

    def test_setuptools_src_layout_resolves_absolute_import(self):
        result = self.snapshot({'pyproject.toml': b'[tool.setuptools.packages.find]\nwhere = ["src"]\n', 'src/pkg/__init__.py': b'', 'src/pkg/sibling.py': b'def run(): pass\n','src/pkg/client.py': b'from pkg.sibling import run\n'})
        self.assertIn('src/pkg/sibling.py', [edge['target'] for edge in result['edges']])

    def test_git_archive_exclusions_do_not_hide_tracked_files(self):
        result = self.snapshot({'.gitattributes': b'hidden.py export-ignore\n', 'hidden.py': b'def allowed(): pass\n'})
        self.assertIn('hidden.py', [file['path'] for file in result['files']])

    def test_mixed_terminators_and_unicode_spans_match_pinned_bytes(self):
        source = b'\xef\xbb\xbf# ' + 'София'.encode() + b'\r\n\rdef example():\n    return 17\r'
        result = self.snapshot({'example.py': source})
        span = result['files'][0]['symbols'][0]['span']
        self.assertEqual((3,4), (span['start_line'], span['end_line']))
        self.assertEqual(b'def example():\n    return 17', source[span['start_byte']:span['end_byte']])

    def test_empty_commit_is_valid_complete_snapshot(self):
        result = self.snapshot({})
        self.assertEqual((0, [], []), (result['counts']['tracked_entries'], result['files'], result['edges']))

if __name__ == '__main__':
    unittest.main(verbosity=2)
