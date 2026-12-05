# Working in BranchBraid

- Start with [START.md](START.md). Read the affected component contract from the [brain index](https://github.com/BRMilev22/BranchBraid/tree/brain).
- Work on the relevant component branch and follow [the release workflow](https://github.com/BRMilev22/BranchBraid/blob/brain/docs/workflow.md). Update architecture, research and cross-component contracts in the brain branch.
- Keep main as the integrated release baseline. Reference the exact brain commit in implementation and release PRs.
- Inspect branch, upstream and working tree before editing or deployment. Preserve work by Boris and Veselin. Use Conventional Commits and the configured Git identity.
- Keep real environment files, credentials, private keys, source exports and database dumps outside Git.
- Run project services in project-dev under /srv/project/BranchBraid. Dev access uses SSH forwarding and databases stay inside the Compose network.
