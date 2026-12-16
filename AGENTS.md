# Guidance for AI Agents

This file gives AI coding agents (and the people driving them) the conventions
for working in the Eclipse Jetty repository. It follows the
[agents.md](https://agents.md) convention and complements the human-facing
[README](README.md), [CONTRIBUTING](CONTRIBUTING.md), and
[SECURITY](SECURITY.md) docs. When this file and those docs disagree, the
human-facing docs win.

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

**Report it privately instead.** Use GitHub's private "Report a Vulnerability"
flow:

- https://github.com/jetty/jetty.project/security/advisories

Read [SECURITY.md](SECURITY.md) first for the full policy, including supported
versions, how experimental features are treated, and the email fallback
(security@jetty.org) for reporters without a GitHub account.

If you are an agent acting on a user's behalf, stop and tell the user what you
found and why it should go through the private advisory process, rather than
filing anything public yourself. Let the human make the disclosure decision.

### Before filing anything public, check for security implications

Even when a bug does not look security-related, ask yourself (and tell the user)
whether it has security implications before anything goes into a public issue or
PR. Crashes, parsing differences, resource exhaustion, authentication or
authorization behavior, path handling, and anything touching untrusted input
deserve that second look. When in doubt, route it through the private advisory
process rather than the public tracker. It is far cheaper to privately
re-confirm that something is harmless than to publicly disclose something that
was not.

### No AI slop

Per [SECURITY.md](SECURITY.md), AI-generated security reports must be
human-verified and should include a real, working proof-of-concept against
actual Jetty code. Do not submit speculative, unverified, or fabricated
findings. Unverified "AI slop" reports waste maintainer time and can get the
reporter banned from the project. If you cannot verify a finding with a concrete
reproduction, say so plainly and leave the judgment to a human.

## General working conventions

- Match the surrounding code style; do not impose new patterns.
- Keep changes scoped to one release line at a time. The active lines and their
  minimum JDKs are described in the project docs; build and test each branch
  with at least its required JDK.
- Run the build and tests before claiming a change is done, and report honestly
  if they fail.
- Do not commit or push unless the user explicitly asks.
- Follow the [Eclipse Contributor Agreement](CONTRIBUTING.md) requirement for
  any contribution.
