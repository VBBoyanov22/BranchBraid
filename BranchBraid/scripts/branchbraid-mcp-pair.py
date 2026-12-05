#!/usr/bin/env python3
"""Pair a local BranchBraid agent with the public snapshot checked out here."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


MANIFEST_PATH = re.compile(r"/mcp/setup/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
GITHUB_REMOTE = re.compile(
    r"(?:https://github\.com/|ssh://git@github\.com/|git@github\.com:)"
    r"([a-z0-9-]{1,39}/[a-z0-9_.-]{1,100})",
    re.IGNORECASE,
)


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def git(workspace, *arguments):
    try:
        return subprocess.check_output(
            ["git", "-C", str(workspace), *arguments], stderr=subprocess.DEVNULL, text=True, timeout=5,
        ).strip()
    except (OSError, subprocess.SubprocessError) as error:
        raise ValueError("Could not read the local Git workspace, origin, or HEAD.") from error


def inspect_workspace(workspace):
    root = Path(git(workspace, "rev-parse", "--show-toplevel")).resolve()
    remote = git(root, "remote", "get-url", "origin").removesuffix(".git")
    match = GITHUB_REMOTE.fullmatch(remote)
    if not match:
        raise ValueError("The workspace origin must be a GitHub repository URL.")
    commit = git(root, "rev-parse", "--verify", "HEAD^{commit}")
    if not re.fullmatch(r"[a-f0-9]{40}", commit):
        raise ValueError("The workspace must have a checked-out Git commit.")
    return root, match.group(1), commit


def loopback_manifest(link):
    url = urlsplit(link)
    if (url.scheme not in {"http", "https"} or url.hostname not in {"127.0.0.1", "localhost", "::1"}
            or url.username is not None or url.password is not None or url.query or url.fragment
            or not MANIFEST_PATH.fullmatch(url.path)):
        raise ValueError("Use the opaque loopback setup link copied from BranchBraid.")
    _ = url.port  # Reject an invalid explicit port.
    return f"{url.scheme}://{url.netloc}", url.path


def request_json(opener, url, fields=None):
    headers = {"Accept": "application/json"}
    body = None
    if fields is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded"
        body = urlencode(fields).encode("ascii")
    with opener.open(Request(url, data=body, headers=headers), timeout=10) as response:
        data = response.read(65_537)
        if len(data) > 65_536:
            raise ValueError("Unexpectedly large BranchBraid response.")
        return json.loads(data)


def pair(origin, path, repository, commit):
    opener = build_opener(ProxyHandler({}), NoRedirects())
    manifest = request_json(opener, origin + path)
    approval = "/v1/github/mcp-pairing/" + path.rsplit("/", 1)[-1]
    required = {
        "protocol": "branchbraid-local-pairing-v1", "challengeMethod": "S256",
        "startPath": path + "/start", "approvalPath": approval, "redeemPath": path + "/redeem", "mcpPath": "/mcp",
    }
    if not isinstance(manifest, dict) or any(manifest.get(name) != value for name, value in required.items()):
        raise ValueError("The server returned an unexpected pairing manifest.")

    verifier = secrets.token_urlsafe(32)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
    started = request_json(opener, origin + required["startPath"], {
        "repository": repository, "commit": commit, "challenge": challenge,
    })
    if not isinstance(started, dict) or started.get("code") != challenge[:8]:
        raise ValueError("The server returned an unexpected pairing code.")
    print(f"Open {origin + approval} in your signed-in browser and enter {challenge[:8]}.", file=sys.stderr)

    deadline = time.monotonic() + 600
    while time.monotonic() < deadline:
        try:
            result = request_json(opener, origin + required["redeemPath"], {"verifier": verifier})
        except HTTPError as error:
            if error.code != 409:
                raise
            time.sleep(2)
            continue
        token = result.get("token", "") if isinstance(result, dict) else ""
        if not isinstance(token, str) or not re.fullmatch(r"bbm_[A-Za-z0-9_-]{43}", token) or result.get("commit") != commit:
            raise ValueError("The server returned an unexpected credential or commit.")
        return token
    raise ValueError("Pairing timed out before it was approved.")


def write_secret(destination, token):
    with tempfile.NamedTemporaryFile(mode="w", encoding="ascii", dir=destination.parent,
                                     prefix=".branchbraid-token-", delete=False) as copy:
        temporary = Path(copy.name)
        try:
            copy.write(token + "\n")
            copy.flush()
            os.fsync(copy.fileno())
            os.link(temporary, destination)
        finally:
            temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", help="Opaque loopback setup link from BranchBraid")
    parser.add_argument("--workspace", type=Path, default=Path.cwd())
    output = parser.add_mutually_exclusive_group(required=True)
    output.add_argument("--token-file", type=Path, help="New restricted file outside the repository")
    output.add_argument("--stdout", action="store_true", help="Explicitly print the credential to standard output")
    args = parser.parse_args()

    try:
        origin, path = loopback_manifest(args.manifest)
        root, repository, commit = inspect_workspace(args.workspace)
        destination = args.token_file.expanduser().resolve() if args.token_file else None
        if destination and (destination.is_relative_to(root) or destination.exists() or not destination.parent.is_dir()):
            raise ValueError("Choose a new token file outside the Git workspace in an existing directory.")
        token = pair(origin, path, repository, commit)
        if destination:
            write_secret(destination, token)
            print(f"Saved the token to {destination}. MCP endpoint is {origin}/mcp.", file=sys.stderr)
        else:
            print(token)
    except HTTPError as error:
        print(f"BranchBraid pairing failed with HTTP {error.code}. Check the link, workspace, and approval.", file=sys.stderr)
        return 1
    except (OSError, URLError, ValueError) as error:
        print(f"BranchBraid pairing failed. {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
