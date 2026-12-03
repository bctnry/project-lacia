# Project documentation

Reference material for the parts of the repository that are not obvious from the code.

| Document | Covers |
|---|---|
| [`server/README.md`](server/README.md) | The hosted-loop server: where its files live, how to build and test it without the app, how it is deployed, and what is left before it is merged into `main`. |
| [`../SERVER_API_DOC.md`](../SERVER_API_DOC.md) | The client's side of the same server: pairing, decide, gateway, crypto envelopes, and the live deployment facts. |
| `HOSTED_LOOP_PLAN.md` | The design and decision record for hosted mode. Kept as a working note in the worktree; intentionally untracked. |
| [`../contract/`](../contract/) | The versioned wire contracts and fixtures. Canonical for both the app and the server. |

The server was merged into `main` on 2026-12-04 (`43b9bff`); both worktrees now carry the
same newer `contract/` revision (adds `episodeId`, removes the obsolete `rawReply` fixture
member, adds the gateway spec).
