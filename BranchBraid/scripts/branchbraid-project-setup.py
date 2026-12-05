#!/usr/bin/env python3
"""Inspect a workspace and propose a public GitHub snapshot to BranchBraid."""

import argparse
from dataclasses import asdict, dataclass
import getpass
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import warnings
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


HEAD = re.compile(r"[0-9a-f]{40}")
REPOSITORY = re.compile(r"[A-Za-z0-9-]{1,39}/[A-Za-z0-9_.-]{1,100}")
REMOTE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]*")
TOKEN = re.compile(r"bbs_[A-Za-z0-9_-]{43}")
MANIFEST_PATH = "/v1/project-setup/manifest"
PROPOSAL_PATH = "/v1/project-setup/proposals"


class SetupError(Exception):
    pass


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


OPENER = build_opener(ProxyHandler({}), NoRedirects())


@dataclass(frozen=True)
class Inspection:
    workspace: str
    kind: str
    local_branch: str | None = None
    head: str | None = None
    dirty: bool | None = None
    remote: str | None = None
    repository_url: str | None = None
    remote_branch: str | None = None
    cached_remote_comparison: str | None = None
    blockers: tuple[str, ...] = ()


def command(arguments, *, cwd=None, environment=None, timeout=12, optional=False):
    try:
        result = subprocess.run(arguments, cwd=cwd, env=environment, timeout=timeout, stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, errors="replace")
    except FileNotFoundError as error:
        raise SetupError(f"Install {arguments[0]} before running this action.") from error
    except (OSError, subprocess.TimeoutExpired) as error:
        raise SetupError(f"{arguments[0]} could not complete this operation.") from error
    if result.returncode:
        if optional:
            return None
        # Git and gh errors can include credentials from a remote URL or local configuration.
        raise SetupError(f"{arguments[0]} did not complete this operation.")
    return result.stdout.strip()


def git_environment(isolated=False):
    environment = {name: value for name, value in os.environ.items() if not name.startswith("GIT_")}
    if isolated:
        environment.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, GIT_TERMINAL_PROMPT="0")
    return environment


def git(workspace, *arguments, optional=False, isolated=False, timeout=12):
    return command(["git", "--no-optional-locks", "-C", str(workspace), *arguments],
                   environment=git_environment(isolated), optional=optional, timeout=timeout)


def valid_repository(value):
    return bool(REPOSITORY.fullmatch(value)) and value.rsplit("/", 1)[-1] not in {".", ".."}


def github_repository(remote):
    scp = re.fullmatch(r"git@github\.com:(.+)", remote, re.IGNORECASE)
    if scp:
        name = scp.group(1).removesuffix(".git")
    else:
        try:
            url = urlsplit(remote)
            standard = ((url.scheme == "https" and url.username is None and url.port in (None, 443))
                        or (url.scheme == "ssh" and url.username == "git" and url.port in (None, 22)))
        except ValueError:
            return None
        if (not standard or url.hostname != "github.com" or url.password is not None
                or url.query or url.fragment or not url.path.startswith("/")):
            return None
        name = url.path[1:].removesuffix(".git")
    return "https://github.com/" + name if valid_repository(name) else None


def inspect_workspace(workspace, remote="origin"):
    workspace = workspace.resolve()
    if not workspace.is_dir():
        raise SetupError("Choose an existing workspace directory.")
    root = git(workspace, "rev-parse", "--show-toplevel", optional=True)
    if root is None:
        bare = git(workspace, "rev-parse", "--is-bare-repository", optional=True)
        if bare == "true" or any(os.path.lexists(parent / ".git") for parent in (workspace, *workspace.parents)):
            return Inspection(str(workspace), "unsupported-git", blockers=("Use a readable Git working tree.",))
        kind = "non-git" if any(workspace.iterdir()) else "empty"
        return Inspection(str(workspace), kind, blockers=("This workspace has no Git repository.",))
    if Path(root).resolve() != workspace:
        return Inspection(str(workspace), "nested-git", blockers=("Select the Git working tree root explicitly.",))

    branch = git(workspace, "symbolic-ref", "--quiet", "--short", "HEAD", optional=True)
    head = git(workspace, "rev-parse", "--verify", "HEAD^{commit}", optional=True)
    dirty = bool(git(workspace, "-c", "core.fsmonitor=false", "-c", "core.untrackedCache=false", "status",
                     "--porcelain=v1", "--untracked-files=normal", "--ignore-submodules=none", "-z"))
    blockers = []
    if head is None:
        blockers.append("The branch has no commit yet.")
    elif not HEAD.fullmatch(head):
        blockers.append("The GitHub setup flow requires a 40-character commit SHA.")
    if branch is None:
        blockers.append("Check out a named branch before proposing this workspace.")
    if dirty:
        blockers.append("The working tree has uncommitted changes. Review and handle them manually.")

    urls = git(workspace, "remote", "get-url", "--all", remote, optional=True)
    repository_url = None
    if not urls:
        blockers.append(f"No {remote!r} fetch remote is configured.")
    else:
        normalized = {github_repository(url) for url in urls.splitlines()}
        if len(normalized) == 1 and None not in normalized:
            repository_url = normalized.pop()
        else:
            blockers.append("The selected fetch remote does not identify a single supported GitHub repository.")

    remote_branch = branch
    if branch and repository_url:
        tracked_remote = git(workspace, "config", "--get", f"branch.{branch}.remote", optional=True)
        tracked_ref = git(workspace, "config", "--get", f"branch.{branch}.merge", optional=True)
        if tracked_remote and tracked_remote != remote:
            blockers.append("The branch tracks a different remote. Select it explicitly or review the Git configuration.")
        elif tracked_ref:
            if not tracked_ref.startswith("refs/heads/") or git(workspace, "check-ref-format", tracked_ref, optional=True) is None:
                blockers.append("The branch does not track a valid remote branch.")
            else:
                remote_branch = tracked_ref.removeprefix("refs/heads/")
    cached = (git(workspace, "rev-parse", "--verify", f"refs/remotes/{remote}/{remote_branch}^{{commit}}", optional=True)
              if repository_url and remote_branch and head else None)
    comparison = "unknown" if cached is None else "matches" if cached == head else "differs"
    return Inspection(str(workspace), "git", branch, head, dirty, remote if urls else None, repository_url,
                      remote_branch, comparison, tuple(blockers))


def request_json(url, *, data=None, token=None):
    headers = {"Accept": "application/json", "User-Agent": "BranchBraid-Project-Setup/1"}
    body = None
    if data is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(data).encode("utf-8")
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    with OPENER.open(Request(url, data=body, headers=headers), timeout=12) as response:
        contents = response.read(65_537)
        if len(contents) > 65_536:
            raise SetupError("The setup server returned an unexpectedly large response.")
        return response.status, json.loads(contents) if contents else {}


def github_public_head(repository_url, branch, expected_head):
    name = repository_url.removeprefix("https://github.com/")
    api = "https://api.github.com/repos/" + name
    try:
        _, repository = request_json(api)
        if (not isinstance(repository, dict) or repository.get("private") is not False
                or repository.get("visibility") != "public" or not isinstance(repository.get("full_name"), str)
                or repository["full_name"].lower() != name.lower()):
            raise SetupError("GitHub did not confirm a public repository at this URL. Handle private or renamed repositories manually.")
        _, ref = request_json(api + "/branches/" + quote(branch, safe=""))
    except HTTPError as error:
        if error.code == 404:
            raise SetupError("GitHub could not confirm a public repository and branch. No proposal was submitted.") from error
        raise SetupError(f"GitHub could not verify the public branch (HTTP {error.code}).") from error
    except (URLError, OSError, ValueError) as error:
        raise SetupError("GitHub could not verify the public branch.") from error
    commit = ref.get("commit") if isinstance(ref, dict) else None
    if not isinstance(commit, dict) or commit.get("sha") != expected_head:
        raise SetupError("Local HEAD differs from the published GitHub branch. Reconcile them manually before proposing.")


def setup_link(raw):
    try:
        url = urlsplit(raw.strip())
        _ = url.port
    except ValueError as error:
        raise SetupError("Use the BranchBraid project setup link from the local preview.") from error
    if (url.scheme not in {"http", "https"} or url.hostname not in {"localhost", "127.0.0.1", "::1"}
            or url.username is not None or url.password is not None or url.query or url.path != "/project-setup"
            or not TOKEN.fullmatch(url.fragment)):
        raise SetupError("Use the BranchBraid project setup link from the local preview.")
    return f"{url.scheme}://{url.netloc}", url.fragment


def propose(inspection, raw_link):
    if inspection.blockers:
        raise SetupError(" ".join(inspection.blockers))
    origin, token = setup_link(raw_link)
    try:
        _, manifest = request_json(origin + MANIFEST_PATH)
    except HTTPError as error:
        raise SetupError(f"The local preview could not serve the setup manifest (HTTP {error.code}).") from error
    except (URLError, OSError, ValueError) as error:
        raise SetupError("The local preview did not return a readable setup manifest.") from error
    if (not isinstance(manifest, dict) or type(manifest.get("version")) is not int or manifest["version"] != 1
            or manifest.get("method") != "POST" or manifest.get("proposalEndpoint") != PROPOSAL_PATH):
        raise SetupError("The setup manifest did not match the BranchBraid protocol.")

    github_public_head(inspection.repository_url, inspection.remote_branch, inspection.head)
    try:
        status, _ = request_json(origin + PROPOSAL_PATH, token=token, data={
            "repositoryUrl": inspection.repository_url, "branch": inspection.remote_branch, "head": inspection.head,
        })
    except HTTPError as error:
        if error.code == 404:
            raise SetupError("The setup link is expired, revoked or unknown. Ask the owner for a new link.") from error
        if error.code == 409:
            raise SetupError("This setup link was already used. Review its pending proposal in the dashboard.") from error
        raise SetupError(f"The local preview could not accept the setup proposal (HTTP {error.code}).") from error
    except (URLError, OSError, ValueError) as error:
        raise SetupError("The local preview did not confirm the proposal. Check the dashboard before retrying.") from error
    if status != 202:
        raise SetupError("The local preview did not acknowledge the setup proposal.")
    print("Proposal sent. Review and approve it in the signed-in BranchBraid dashboard.")


def consent(summary, phrase):
    if not sys.stdin.isatty():
        raise SetupError("This action requires confirmation from a person in an interactive terminal.")
    print(summary, file=sys.stderr)
    if input(f"Type {phrase!r} to continue: ").strip() != phrase:
        raise SetupError("Confirmation did not match. No changes were made.")


def initialize(workspace):
    if inspect_workspace(workspace).kind not in {"empty", "non-git"}:
        raise SetupError("Choose a folder outside an existing Git working tree.")
    consent(f"Initialize a Git repository in {workspace}. Existing files will stay unstaged and no remote will be added.", "initialize")
    if inspect_workspace(workspace).kind not in {"empty", "non-git"}:
        raise SetupError("The workspace changed. Inspect it again before initializing.")
    git(workspace, "init", "--initial-branch=main", "--template=", isolated=True)
    print("Git initialized. Review and publish selected files manually before proposing the workspace.")


def gh(*arguments, cwd):
    environment = git_environment()
    environment["GH_HOST"] = "github.com"
    environment["GH_PROMPT_DISABLED"] = "1"
    return command(["gh", *arguments], cwd=cwd, environment=environment, timeout=30)


def create_empty_public(workspace, name):
    if not valid_repository(name) or name.endswith(".git"):
        raise SetupError("Enter an explicit GitHub name in owner/repository form.")
    if inspect_workspace(workspace).kind != "empty":
        raise SetupError("Choose an empty non-Git directory. Existing files or Git history must be handled manually.")
    consent(f"Create public GitHub repository {name}, publish one commit with no files and check it out in {workspace}.",
            f"create public {name}")
    if inspect_workspace(workspace).kind != "empty":
        raise SetupError("The workspace changed. Choose an empty non-Git directory.")

    url = "https://github.com/" + name
    with tempfile.TemporaryDirectory(prefix="branchbraid-empty-") as directory:
        scratch = Path(directory)
        try:
            account = json.loads(gh("api", "--hostname", "github.com", "user", cwd=scratch))
        except ValueError as error:
            raise SetupError("Could not verify the active GitHub CLI account.") from error
        login = account.get("login") if isinstance(account, dict) else None
        account_id = account.get("id") if isinstance(account, dict) else None
        if (not isinstance(login, str) or not re.fullmatch(r"[A-Za-z0-9-]{1,39}", login)
                or type(account_id) is not int or account_id < 1):
            raise SetupError("Could not verify the active GitHub CLI account.")

        git(scratch, "init", "--initial-branch=main", "--object-format=sha1", "--template=", isolated=True)
        git(scratch, "-c", f"user.name={login}", "-c", f"user.email={account_id}+{login}@users.noreply.github.com",
            "-c", "commit.gpgsign=false", "-c", f"core.hooksPath={os.devnull}",
            "commit", "--allow-empty", "-m", "Initialize empty repository", isolated=True)
        head = git(scratch, "rev-parse", "--verify", "HEAD^{commit}", isolated=True)
        if (not HEAD.fullmatch(head) or git(scratch, "rev-list", "--max-count=2", head, isolated=True) != head
                or git(scratch, "ls-tree", "--full-tree", "--name-only", head, isolated=True)):
            raise SetupError("Could not verify an isolated and file-free root commit. Nothing was published.")

        gh("repo", "create", name, "--public", cwd=scratch)
        try:
            published = json.loads(gh("api", "--hostname", "github.com", "repos/" + name, cwd=scratch))
            if (not isinstance(published, dict) or published.get("private") is not False
                    or published.get("visibility") != "public" or not isinstance(published.get("full_name"), str)
                    or published["full_name"].lower() != name.lower()):
                raise SetupError("Could not verify the new public repository.")
            git(scratch, "-c", "credential.helper=", "-c", "credential.https://github.com.helper=!gh auth git-credential",
                "push", "--no-verify", "--no-follow-tags", url + ".git", f"{head}:refs/heads/main", isolated=True, timeout=45)
            if any(workspace.iterdir()):
                raise SetupError("The destination is no longer empty.")
            git(scratch, "-c", "credential.helper=", "-c", "credential.https://github.com.helper=!gh auth git-credential",
                "clone", "--template=", "--no-tags", "--branch", "main", url + ".git", str(workspace), isolated=True, timeout=45)
        except (SetupError, ValueError) as error:
            raise SetupError(f"The public repository {url} was created, but setup did not finish. Inspect it before retrying.") from error
    print(f"Checked out the file-free public repository {url}. Use your existing setup link to propose this workspace.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("inspect", "propose", "init", "create-empty-public"), nargs="?", default="inspect")
    parser.add_argument("--workspace", type=Path, default=Path.cwd())
    parser.add_argument("--remote", default="origin", help="existing fetch remote to inspect or propose")
    parser.add_argument("--link-stdin", action="store_true", help="read the setup link from standard input without echo")
    parser.add_argument("--name", help="explicit owner/repository name for create-empty-public")
    parser.add_argument("--visibility", choices=("public",), help="explicit visibility for create-empty-public")
    args = parser.parse_args()
    if not REMOTE.fullmatch(args.remote):
        parser.error("Choose a Git remote name.")
    if args.action == "create-empty-public" and (not args.name or not args.visibility):
        parser.error("create-empty-public requires --name owner/repository and --visibility public.")
    workspace = args.workspace.expanduser().resolve()

    try:
        if args.action == "init":
            initialize(workspace)
        elif args.action == "create-empty-public":
            create_empty_public(workspace, args.name)
        else:
            inspection = inspect_workspace(workspace, args.remote)
            if args.action == "inspect":
                print(json.dumps(asdict(inspection), indent=2))
            else:
                if inspection.blockers:
                    raise SetupError(" ".join(inspection.blockers))
                if args.link_stdin and sys.stdin.isatty():
                    raise SetupError("Use the hidden prompt to paste a setup link in an interactive terminal.")
                if not args.link_stdin and not sys.stdin.isatty():
                    raise SetupError("Use --link-stdin to supply the setup link without echo in non-interactive sessions.")
                with warnings.catch_warnings():
                    warnings.simplefilter("error", getpass.GetPassWarning)
                    link = sys.stdin.readline(4_097) if args.link_stdin else getpass.getpass("Paste the setup link (hidden): ")
                propose(inspection, link)
    except getpass.GetPassWarning:
        print("BranchBraid setup stopped. This terminal could not hide the link.", file=sys.stderr)
        return 1
    except OSError:
        print("BranchBraid setup stopped. Could not read or write the selected workspace.", file=sys.stderr)
        return 1
    except (SetupError, EOFError, KeyboardInterrupt) as error:
        print(f"BranchBraid setup stopped. {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
