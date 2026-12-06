# Contributing

## Taking an issue

- Comment `/claim` on an open issue to take it. The issue is assigned to you and gets the `in progress` label. If someone else already has it, the bot tells you.
- Comment `/release` if you stop working on it, so someone else can take it.
- Issues with the `in progress` label are taken: pick another one, or ask on the issue.

## Labels

| Label | Meaning |
|---|---|
| `bug` | Something does not work: a false flag, a missed cheat, an error |
| `enhancement` | A new check or feature |
| `idea` | A proposal to discuss on the issue before writing code |
| `aim` | Aim and combat checks |
| `fabric` | The Fabric mod |
| `in progress` | Someone is working on it (taken with `/claim`) |

## Pull requests

- Write `Fixes #N` in the description, so the issue closes when the pull request is merged.
- The CI builds the plugin and the Fabric mod, and checks that the plugin works with the Paper 26.x API and on Java 21.
- Do not copy code from GPL projects: this project is Apache 2.0.
- By contributing you agree that your contribution is licensed under the Apache License 2.0.
