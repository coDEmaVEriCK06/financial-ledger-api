# AGENTS.md

Instructions for any AI agent (Claude Code, Codex, Cursor, etc.) and any human working in this repository. **Read this file first.**

## 1. Project

**Financial Ledger & Digital Wallet API**: a backend that exposes a REST API to create wallets, transfer money between them, and keep a tamper-evident, double-entry ledger.

Core principles: ACID transactions, data integrity, idempotency, clean API design.

| ID | Requirement |
|---|---|
| FR-1 | Wallet initialization; every balance is backed by double-entry ledger entries |
| FR-2 | Idempotent transfers (`Idempotency-Key` header) |
| FR-3 | Safe concurrent transfers on the same wallet (no race conditions) |
| FR-4 | Immutable audit trail; corrections are reversal transactions |
| FR-5 | Reconciliation endpoint (credits = debits, balances = ledger sums) |

The full requirements are in the SRS: [`docs/SRS_Final.pdf`](docs/SRS_Final.pdf) is the baseline, and [`docs/srs.md`](docs/srs.md) is its entry point. The stack is **Java 21, Spring Boot 4.2 and PostgreSQL 18**, with Maven, Flyway, Checkstyle, JUnit 5 and MockMvc ([ADR-001](docs/adr/ADR-001-technology-stack.md)). Concurrency, idempotency and tamper evidence follow [ADR-002](docs/adr/ADR-002-concurrency.md), [ADR-003](docs/adr/ADR-003-idempotency.md) and [ADR-004](docs/adr/ADR-004-tamper-evidence.md). A change that departs from an ADR needs a new or updated ADR first.

## 2. Repository layout

```
AGENTS.md          ← this file
CLAUDE.md          ← points Claude Code at this file
README.md          ← project overview
brain/             ← the team's second brain (Obsidian vault)
skills/            ← agent skills (one folder per skill, each with SKILL.md)
docs/              ← SRS, design docs, ADRs (docs/adr/), traceability matrix, test evidence (docs/testing/), demo runbook (docs/demo/)
src/main/  src/test/  ← Java application code and its tests (Spring Boot, ADR-001)
pom.xml  mvnw  .mvn/  ← Maven build and the Maven wrapper
config/checkstyle/    ← Java lint rules
docker-compose.yml    ← local PostgreSQL 18 for running the API
.github/workflows/ ← CI: validates brain and skills, lint, secret scan, Java build and tests
scripts/           ← repo tooling: brain and skill validators, Stage 3 verification and benchmark runners, demo start/stop scripts (scripts/demo/)
tests/             ← validator regression tests (Python)
```

**Before opening a PR**, run the same checks CI runs:

```
pip install -r scripts/requirements.txt
python scripts/validate_skills.py
python scripts/validate_brain.py
python -m pytest -q tests
./mvnw verify
```

`./mvnw verify` needs Docker running but not `docker compose up`: the tests start their own PostgreSQL 18 with Testcontainers. Compose is still needed to run the API.

## 3. Ground rules (apply to humans and AI)

1. **Every change goes through a pull request** with at least one human review. That includes code, skills, docs and brain notes (SB-5).
2. **A human reviews every AI-generated change.** The team is responsible for every merged line.
3. **Never put secrets** (tokens, passwords, API keys) in the repo, in brain notes, or in prompts to AI tools.
4. **Money is never a float.** Use integer minor units (paise/cents) or an exact decimal type (TQ-6).
5. **Ledger rows are never updated or deleted.** Corrections are new reversal transactions (FR-4).
6. Link work to requirement IDs (FR-x, NFR-x, SK-x, TQ-x, and the SDLC IDs SE-x, SB-x) in commits, PRs, issues and notes.
7. **Record significant AI sessions** as an `ai-session` note (template: `brain/templates/ai-session.md`): the goal, what worked, what failed or needed correction, and what changed after human review. A `brain/log.md` line alone is not enough. Record AI help in `brain/log.md`, for example `(+ Claude)`. Commits and PRs carry only the human author: no `Co-Authored-By` AI trailers and no "Generated with" lines.
8. **Anything that starts the API locally** (a skill, test runner or demo script) uses a local Docker engine only, builds the API's environment explicitly instead of inheriting `SPRING_*`, `DB_*` or JVM options, and cleans up only the resources it created. `local-check` and `scripts/demo/` show how (DEF-01, DEF-02, DEF-04).

## 4. The brain (`brain/`)

### 4.1 Structure (PARA)

| Folder | Holds | Example |
|---|---|---|
| `inbox/` | New, unsorted notes. Every new note lands here first. | `inbox/idempotency-keys.md` |
| `projects/` | Active work with a deadline | `projects/stage-1-requirements.md` |
| `areas/` | Ongoing responsibilities with no end date | `areas/code-review.md` |
| `resources/` | Reference knowledge | `resources/double-entry-bookkeeping.md` |
| `archive/` | Inactive or finished material | `archive/stage-1-requirements.md` |
| `templates/` | Note templates, not notes. Validators and link checks skip this folder. | `templates/research-note.md` |

- `brain/index.md` is the entry point. Read it before answering anything from the brain.
- `brain/log.md` records **every** brain-skill run.

### 4.2 Note rules (schema)

- **Filename:** `kebab-case.md`, lowercase, no spaces (e.g. `acid-transactions.md`). AI session notes: `ai-session-YYYY-MM-DD-topic.md`. Meetings: `meeting-YYYY-MM-DD-topic.md`. Stage reviews: `stage-N-review.md`.
- **Every note starts with this YAML frontmatter:**

```yaml
---
title: Human-readable title
type: research | resource | project | area | ai-session | stage-review | meeting | meta
author: <github-username>   # comma-separated if several, e.g. "alice, bob"
created: YYYY-MM-DD
updated: YYYY-MM-DD
tags: [topic, topic]
requirements: [FR-2]        # requirement IDs this note supports; [] if none
sources: []                 # URLs or document names; [] if none
status: draft | reviewed
---
```

- **Templates:** new notes start from `brain/templates/`. Replace every `{{...}}` placeholder. `title` is human-readable ("ACID Transactions"), even though the filename is kebab-case. `meta` is only for `index.md` and `log.md`.
- **Links (SB-1):** use `[[wikilinks]]` to other notes (the filename without `.md`). Every note except `index.md` and `log.md` links to **at least one** other note. Reference issues and PRs as `#12` or full URLs.
- **Write in your own words.** Summarise sources; never paste whole articles. Quotes stay short and in quotation marks.
- **Never invent sources.** If a fact has no source, say so.
- **Author** is always a human team member, even when an AI wrote the text (the human who asked for it and reviewed it).
- **ADRs and skills cite at least one brain note (SB-3).**

### 4.3 Brain skills

| Skill | Use it when |
|---|---|
| [`skills/brain-ingest`](skills/brain-ingest/SKILL.md) | Adding new material (article, PDF, video, meeting, AI session) to the brain |
| [`skills/brain-refine`](skills/brain-refine/SKILL.md) | Sorting the inbox into PARA, merging duplicates, fixing links, updating the index |
| [`skills/brain-query`](skills/brain-query/SKILL.md) | Answering a question from the brain, or drafting a document (SRS, ADR) from it |

When a task matches a skill, **open its `SKILL.md` and follow it step by step.** Every run appends a line to `brain/log.md`.

Project skills (evaluated before each stage submission, TQ-7; results in [`docs/testing/skill-evaluations.md`](docs/testing/skill-evaluations.md)):

| Skill | Use it when |
|---|---|
| [`skills/local-check`](skills/local-check/SKILL.md) | Checking that a fresh clone builds, passes its tests and serves the read-only API, including reconciliation (SK-2) |
| [`skills/simulate-transfer`](skills/simulate-transfer/SKILL.md) | Demonstrating the API end to end on a disposable ledger: funding, transfer, replay, concurrent debits, reconciliation (SK-1) |

### 4.4 Logging

Append one line per run to `brain/log.md`, newest at the bottom:

```
- YYYY-MM-DD | <skill or action> | <human author> (+ AI agent if used) | <what was done> | [[note-a]], [[note-b]]
```

## 5. Team

| Member | GitHub |
|---|---|
| Aryan Khadgi | [`Oct8Hacker`](https://github.com/Oct8Hacker) |
| Om | [`OmAghera`](https://github.com/OmAghera) |
| Taneesh | [`Taneesh-Bhojawala`](https://github.com/Taneesh-Bhojawala) |
| Hrishabh | [`coDEmaVEriCK06`](https://github.com/coDEmaVEriCK06) |

Use the GitHub username in every note's `author` field.

**Tracks** (each member is the primary reviewer for their track; assignment to be agreed by the team):

| Role | Track | Owner |
|---|---|---|
| P1 | Ledger & database core | _to be assigned_ |
| P2 | API, validation & security | _to be assigned_ |
| P3 | Testing & CI | _to be assigned_ |
| P4 | Docs, brain & skills | _to be assigned_ |
