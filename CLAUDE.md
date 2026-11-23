# Context

This repo is phase 2 of a course project: our team is improving an event
ticketing system that another team wrote in phase 1. Every commit before the
`phase-01-baseline` tag belongs to the phase 1 team. That code is the starting
point, not the style reference: when changing or adding code, follow the
conventions in this file and do not copy existing patterns just because they
are already there.

Phase 2 work: `git diff phase-01-baseline..main`.

# Conventions

- Commits follow Conventional Commits: `<type>[scope][!]: <description>`.
- Changes reach `main` only through a PR; the `build` CI check must pass
  before merge (enforced by branch protection, admins included).
- Docs are English only (`X.md`) while building. Vietnamese translations
  (`X.vi.md`, full diacritics, technical terms stay as is) of the main docs
  (README, improvement report, ADRs) are added after implementation, before
  the submission deadline.
- Build and test: `./mvnw clean verify` (needs Docker: tests start
  PostgreSQL with Testcontainers).

## Agent skills

### Issue tracker

GitHub Issues on `14m6d4/sa-phase-02`. See `docs/agents/issue-tracker.md`.

### Triage labels

Default five-role vocabulary (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` + `docs/adr/` at the repo root. See `docs/agents/domain.md`.
