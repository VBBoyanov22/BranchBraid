# BranchBraid indexer

The worker builds a deterministic code map from a local Git repository and a full commit SHA. It needs Python 3.10+ and Git on PATH.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r indexer/requirements.txt
repo=/path/to/local/repository
commit=$(git -C "$repo" rev-parse HEAD)
output_dir=$(mktemp -d)
.venv/bin/python -m indexer.snapshot --repo "$repo" --commit "$commit" --output "$output_dir/snapshot.json"
```

All eligible regular UTF-8 text files get a manifest entry and bounded line chunks. Language recognition uses filenames and extensions. An unknown extension can still get text coverage. Python, JavaScript, TypeScript, Java, Go, Rust, C, C++, C#, Ruby, PHP, Kotlin, and Swift have structural adapters. The graph resolves local Python imports, explicit Java imports of top-level project types (including static members), and static relative JavaScript and TypeScript imports. Link resolution for other languages and build-specific aliases requires dedicated adapters.

Evidence spans use half-open byte ranges in the original blob and inclusive, one-based line numbers. The worker stores source locations and identifiers and writes the artifact atomically. Use a destination outside the repository when indexing private code.

Run tests with `.venv/bin/python -m unittest discover -s indexer/tests -v`. Set `BRANCHBRAID_INDEXER_PYTHON` to the absolute path of the virtual environment’s Python when running Spring Boot. The worker uses locally installed grammars during indexing.

The broader indexing and storage contracts are in the [brain indexer specification](https://github.com/BRMilev22/BranchBraid/blob/dbf9fcb4656d4ffcc6648d9d495bbcafb3c12093/docs/indexer.md).

The optional `--public-source` flag includes literal source excerpts for public-repository search. The worker keeps at most 8 KiB per eligible text file and 1 MiB per snapshot in Git tree order. File records mark incomplete coverage. Default and private indexing retain structural evidence only.

For a public refresh the backend supplies the active snapshot for the same account, repository and branch. The worker reuses structural observations when the parser profile, path, blob and Python module still match. Every build reapplies visibility and excerpt limits, revisits import resolution against the entire target tree, and constructs the same artifact as a clean build. Git fetch and blob reading still cover the new commit.
