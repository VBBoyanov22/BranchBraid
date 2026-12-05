import contextlib
from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError


loader = SourceFileLoader("branchbraid_project_setup", str(Path(__file__).parents[1] / "branchbraid-project-setup.py"))
module = module_from_spec(spec_from_loader(loader.name, loader))
sys.modules[loader.name] = module
loader.exec_module(module)

SHA = "a" * 40
TOKEN = "bbs_" + "Z" * 43
ORIGIN = "http://127.0.0.1:5173"
SETUP_LINK = ORIGIN + "/project-setup#" + TOKEN


class ProjectSetupTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.workspace = Path(self.temporary.name)

    def git(self, *args):
        return module.git(self.workspace, *args, isolated=True)

    def initialize(self):
        self.git("init", "--initial-branch=main", "--template=")

    def commit(self):
        self.git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "commit", "--allow-empty", "-m", "Fixture")
        return self.git("rev-parse", "HEAD")

    def test_detects_empty_non_git_nested_unborn_dirty_and_missing_remote(self):
        self.assertEqual(module.inspect_workspace(self.workspace).kind, "empty")
        (self.workspace / "local.txt").write_text("leave unstaged")
        self.assertEqual(module.inspect_workspace(self.workspace).kind, "non-git")
        self.initialize()
        unborn = module.inspect_workspace(self.workspace)
        self.assertEqual(unborn.local_branch, "main")
        self.assertIsNone(unborn.head)
        self.assertTrue(unborn.dirty)
        self.assertIsNone(unborn.remote)
        (self.workspace / "local.txt").unlink()
        head = self.commit()
        no_remote = module.inspect_workspace(self.workspace)
        self.assertEqual(no_remote.head, head)
        self.assertFalse(no_remote.dirty)
        self.assertIn("fetch remote", " ".join(no_remote.blockers))
        child = self.workspace / "child"
        child.mkdir()
        self.assertEqual(module.inspect_workspace(child).kind, "nested-git")

    def test_reads_named_upstream_and_reports_cached_remote_mismatch(self):
        self.initialize()
        old = self.commit()
        head = self.commit()
        self.git("remote", "add", "origin", "git@github.com:sample/workspace.git")
        self.git("config", "branch.main.remote", "origin")
        self.git("config", "branch.main.merge", "refs/heads/published")
        self.git("update-ref", "refs/remotes/origin/published", old)
        inspection = module.inspect_workspace(self.workspace)
        self.assertEqual(inspection.head, head)
        self.assertEqual(inspection.local_branch, "main")
        self.assertEqual(inspection.remote_branch, "published")
        self.assertEqual(inspection.cached_remote_comparison, "differs")
        self.assertEqual(inspection.repository_url, "https://github.com/sample/workspace")
        self.assertFalse(inspection.blockers)
        self.git("update-ref", "refs/remotes/origin/published", head)
        self.assertEqual(module.inspect_workspace(self.workspace).cached_remote_comparison, "matches")

    def test_remote_credentials_are_never_returned(self):
        self.initialize()
        self.commit()
        self.git("remote", "add", "origin", "https://user:fixture-secret@github.com/sample/workspace")
        inspection = module.inspect_workspace(self.workspace)
        self.assertIsNone(inspection.repository_url)
        self.assertTrue(inspection.blockers)
        self.assertNotIn("fixture-secret", repr(inspection))

    def test_init_requires_consent_and_leaves_existing_files_unstaged(self):
        file = self.workspace / "source.txt"
        file.write_text("workspace data")
        with patch.object(module, "consent", side_effect=module.SetupError("Not approved")):
            with self.assertRaises(module.SetupError):
                module.initialize(self.workspace)
        self.assertFalse((self.workspace / ".git").exists())
        with patch.object(module, "consent") as confirm, contextlib.redirect_stdout(io.StringIO()):
            module.initialize(self.workspace)
        self.assertEqual(confirm.call_args.args[1], "initialize")
        self.assertEqual(file.read_text(), "workspace data")
        self.assertEqual(self.git("ls-files"), "")
        self.assertEqual(self.git("remote"), "")

    def test_empty_creation_only_pushes_a_proven_file_free_root_commit(self):
        calls = []
        real_git = module.git

        def fake_gh(*arguments, cwd):
            self.assertNotEqual(cwd, self.workspace)
            calls.append(arguments)
            if arguments[-1] == "user":
                return json.dumps({"id": 42, "login": "fixture-user"})
            if arguments[-1] == "repos/fixture-user/new":
                return json.dumps({"full_name": "fixture-user/new", "private": False, "visibility": "public"})
            return ""

        def fake_git(workspace, *arguments, **kwargs):
            if "push" in arguments:
                calls.append(arguments)
                self.assertNotEqual(workspace, self.workspace)
                self.assertIn("--no-follow-tags", arguments)
                self.assertNotIn("--force", arguments)
                self.assertEqual(arguments[-2], "https://github.com/fixture-user/new.git")
                head, ref = arguments[-1].split(":")
                self.assertEqual(ref, "refs/heads/main")
                self.assertEqual(real_git(workspace, "rev-list", head, isolated=True), head)
                self.assertEqual(real_git(workspace, "ls-tree", "-r", head, isolated=True), "")
                self.assertIn("42+fixture-user@users.noreply.github.com",
                              real_git(workspace, "show", "-s", "--format=%ae", head, isolated=True))
                return ""
            if "clone" in arguments:
                calls.append(arguments)
                self.assertEqual(arguments[-2:], ("https://github.com/fixture-user/new.git", str(self.workspace)))
                real_git(workspace, "clone", "--no-tags", "--branch", "main", str(workspace), str(self.workspace), isolated=True)
                real_git(self.workspace, "remote", "set-url", "origin", arguments[-2], isolated=True)
                return ""
            self.assertFalse("add" in arguments or "push" in arguments)
            return real_git(workspace, *arguments, **kwargs)

        with (patch.object(module, "consent") as confirm, patch.object(module, "gh", fake_gh),
              patch.object(module, "git", fake_git), contextlib.redirect_stdout(io.StringIO())):
            module.create_empty_public(self.workspace, "fixture-user/new")
        self.assertEqual(confirm.call_args.args[1], "create public fixture-user/new")
        self.assertIn(("repo", "create", "fixture-user/new", "--public"), calls)
        self.assertEqual(self.git("remote", "get-url", "origin"), "https://github.com/fixture-user/new.git")
        self.assertEqual(self.git("ls-files"), "")
        with patch.object(module, "gh") as unavailable_gh:
            with self.assertRaisesRegex(module.SetupError, "empty non-Git directory"):
                module.create_empty_public(self.workspace, "fixture-user/other")
        unavailable_gh.assert_not_called()
        self.assertEqual(self.git("remote", "get-url", "origin"), "https://github.com/fixture-user/new.git")

    def test_proposal_sends_only_verified_public_metadata_and_header(self):
        inspection = module.Inspection(str(self.workspace), "git", "main", SHA, False, "origin",
                                       "https://github.com/example/workspace", "topic/one", "unknown")
        replies = [
            (200, {"version": 1, "method": "POST", "proposalEndpoint": module.PROPOSAL_PATH}),
            (200, {"full_name": "example/workspace", "private": False, "visibility": "public"}),
            (200, {"commit": {"sha": SHA}}),
            (202, {}),
        ]
        with patch.object(module, "request_json", side_effect=replies) as request, contextlib.redirect_stdout(io.StringIO()) as output:
            module.propose(inspection, SETUP_LINK)
        self.assertNotIn(TOKEN, output.getvalue())
        self.assertEqual(request.call_args_list[0].args, (ORIGIN + module.MANIFEST_PATH,))
        self.assertEqual(request.call_args_list[2].args, ("https://api.github.com/repos/example/workspace/branches/topic%2Fone",))
        self.assertEqual(request.call_args_list[2].kwargs, {})
        self.assertEqual(request.call_args.args, (ORIGIN + module.PROPOSAL_PATH,))
        self.assertEqual(request.call_args.kwargs, {"token": TOKEN, "data": {
            "repositoryUrl": "https://github.com/example/workspace", "branch": "topic/one", "head": SHA,
        }})

    def test_private_mismatch_expired_and_replay_paths_do_not_retry(self):
        inspection = module.Inspection(str(self.workspace), "git", "main", SHA, False, "origin",
                                       "https://github.com/example/workspace", "main", "unknown")
        manifest = (200, {"version": 1, "method": "POST", "proposalEndpoint": module.PROPOSAL_PATH})
        public = (200, {"full_name": "example/workspace", "private": False, "visibility": "public"})
        branch = (200, {"commit": {"sha": SHA}})
        cases = [
            ([manifest, (200, {"private": True})], "private", 2),
            ([manifest, public, (200, {"commit": {"sha": "b" * 40}})], "differs", 3),
            ([manifest, public, branch, HTTPError(ORIGIN, 404, "", None, None)], "expired", 4),
            ([manifest, public, branch, HTTPError(ORIGIN, 409, "", None, None)], "already used", 4),
        ]
        for responses, message, calls in cases:
            with (self.subTest(message=message), patch.object(module, "request_json", side_effect=responses) as request,
                  self.assertRaisesRegex(module.SetupError, message)):
                module.propose(inspection, SETUP_LINK)
            self.assertEqual(request.call_count, calls)

    def test_setup_link_rejects_an_external_or_token_query_url(self):
        for link in [
            "https://public.example/project-setup#" + TOKEN,
            ORIGIN + "/project-setup?token=" + TOKEN,
            "http://127.0.0.1:5173@public.example/project-setup#" + TOKEN,
        ]:
            with self.subTest(link=link.split("#")[0]), self.assertRaises(module.SetupError):
                module.setup_link(link)


if __name__ == "__main__":
    unittest.main()
