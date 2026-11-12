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
- Docs are bilingual: English in `X.md`, Vietnamese translation in `X.vi.md`
  (full diacritics, technical terms stay as is). Update both in the same change.
- Build and test: `./mvnw clean verify` (needs Postgres, see `docker-compose.yml`).
