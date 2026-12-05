# Start here

1. Read the [BranchBraid brain](https://github.com/BRMilev22/BranchBraid/blob/brain/START.md) and [architecture](https://github.com/BRMilev22/BranchBraid/blob/brain/docs/architecture.md).
2. Pick a component branch from the [workflow](https://github.com/BRMilev22/BranchBraid/blob/brain/docs/workflow.md). Read its contract and note the brain commit used for the implementation.
3. Target integration PRs at the selected release branch. Merge the release into main after cross-component verification, then tag the tested commit.

For development on the shared VM, see [environment and operations](https://github.com/BRMilev22/BranchBraid/blob/brain/docs/operations.md). Use [AGENTS.md](AGENTS.md) for repository rules.

## Backend integration preview

This release branch targets the Hosted Managed public-repository flow. Its design reference is [brain `dbf9fcb`](https://github.com/BRMilev22/BranchBraid/blob/dbf9fcb/docs/architecture.md).

1. Start PostgreSQL and the backend using the [backend instructions](backend/README.md). Enable local MCP for agent pairing. To enable the local multilingual model, follow the [embedding setup](embeddings/README.md).
2. Open the [same-origin Compose frontend preview](frontend/README.md#compose-preview-over-one-ssh-tunnel) over one SSH tunnel, or start Vite using the forwarded backend origin. Sign in and create a project in the workspace. Open **Agent setup**, issue a setup link and give it to the coding agent in the local folder. Review its proposed public repository, branch and exact commit, then select **Approve and index**. A previously saved repository connection can also be linked directly.
3. On the indexing page, create an agent link for the published commit. Open it from a client working in a checkout of that same repository and commit. Approve the pairing code in the signed-in browser.
4. Ask the client to list tools and search. Check its returned commit, path and source lines against the checkout. The previous published index remains readable while a replacement is being built.
