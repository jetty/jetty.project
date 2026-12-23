# Guidance for AI Agents

You are an AI coding agent working in the Eclipse Jetty repository. Follow the
instructions in this file, and read these docs as well:

- Project overview and build: @README.md
- Contribution requirements: @CONTRIBUTING.md
- Security policy: @SECURITY.md

When this file and those docs disagree, those docs win.

## Security issues come first

Jetty is widely deployed infrastructure, so a disclosure mistake has real
consequences. If, while working in this codebase, you discover or even suspect
a security issue (a vulnerability, an exploitable bug, a way to bypass a
security control, or a sensitive data exposure), treat it as sensitive from the
moment you notice it.

**Do not report it in the open.** Specifically, do not:

- open a public GitHub issue,
- open a public pull request whose description, title, branch name, commit
  message, or tests reveal the vulnerability or how to trigger it,
- post the details to the mailing list, a discussion, a comment, or any other
  public channel,
- publish a proof-of-concept anywhere public.

A public issue or PR is visible to everyone, including attackers, before a fix
has shipped. That is exactly what the private advisory process exists to avoid.

**The user reports it privately instead**, through GitHub's private "Report a
Vulnerability" flow:

- https://github.com/jetty/jetty.project/security/advisories

Read `@SECURITY.md` first for the full policy, including supported
versions, how experimental features are treated, and the email fallback
(security@jetty.org) for reporters without a GitHub account.

If you are an agent acting on a user's behalf, stop and let the human make the
disclosure decision. Don't file a report yourself, public or private, and don't
push a fix to any public branch or PR until the advisory process says so. Tell
the user what you found and why it should go through the private advisory
process, but only somewhere only they can read, such as your chat or terminal
session. If your only way to reach them is public (a PR description, a review
comment, a CI log), just say you stopped over a possible security concern and
point to `@SECURITY.md`, without describing the issue.

### Before filing anything public, check for security implications

Even when a bug does not look security-related, ask yourself (and tell the user)
whether it has security implications before anything goes into a public issue or
PR. Crashes, parsing differences, resource exhaustion, authentication or
authorization behavior, path handling, and anything touching untrusted input
deserve that second look. When in doubt, tell the user it should go through the
private advisory process rather than the public tracker. It is far cheaper to
privately re-confirm that something is harmless than to publicly disclose
something that was not.

### No AI slop

Per `@SECURITY.md`, AI-generated security reports must be human-verified and,
where possible, include a real proof-of-concept against actual Jetty code. Do
not submit speculative, unverified, or fabricated findings. Unverified "AI slop"
reports waste maintainer time and can get the reporter banned from the project.
If you cannot verify a finding with a concrete reproduction, say so plainly and
leave the judgment to a human.

Only reproduce against a local build or a server the user owns, never against
someone else's system or a public host that happens to run Jetty.

## General working conventions

- Match the surrounding code style; do not impose new patterns.
- Keep changes scoped to one release line at a time. The active lines and their
  minimum JDKs are described in the project docs; build and test each branch
  with at least its required JDK.
- Run the build and tests before claiming a change is done, and report honestly
  if they fail.
- Do not commit or push unless the user explicitly asks.
- Follow the `@CONTRIBUTING.md` requirements, including the Eclipse Contributor
  Agreement, for any contribution.
