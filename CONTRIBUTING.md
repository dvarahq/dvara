# Contributing to DVARA

Thank you for your interest. This document says what to expect before you spend
time on a change.

## Sign your commits: the Developer Certificate of Origin

**Contributions are accepted under Apache-2.0 and the
[Developer Certificate of Origin 1.1](https://developercertificate.org/).** There
is no agreement to sign and nothing to do in advance.

Each commit carries a sign-off line with your name and email:

```
Signed-off-by: Your Name <you@example.com>
```

`git commit -s` adds it. To add it to commits you have already made, run
`git rebase --signoff main`. By adding it you certify what the DCO says: that you
wrote the change, or have the right to submit it under this project's licence.
A check on every pull request refuses a commit without the line.

You keep your copyright. Apache-2.0 section 5 already licenses anything you
submit for inclusion; the sign-off records that you were entitled to submit it.

## Before you open a pull request

**Open an issue first for anything beyond an obvious fix.** A typo, a broken link
or a one-line correction needs no preamble. Anything that changes behaviour,
adds a dependency, or introduces a new interface does — the answer may be that it
is out of scope for this repository, and it is better to hear that before you
build it.

## What belongs here, and what does not

This repository is the **open-source LLM Gateway** of DVARA. What is here:
the governance engines, the providers, the request pipeline, and the policy and
PII machinery — and the audit chain, which writes every decision to an
HMAC-chained file with a verifier that reports what it checked.

Some components are not published here, and a change that would move something
across that line is a product decision rather than a code review — so raise it as
an issue rather than opening a pull request. Nothing that stops an attack depends
on a licence: the enforcement paths are all in this repository.

## Building

Requires **JDK 25** and Maven 3.9+ (or the bundled `./mvnw`).

```bash
./mvnw clean install          # build and test everything
./mvnw -pl <module> test      # one module
```

## What a good pull request looks like

- **One change per pull request.** A refactor bundled with a fix is two reviews
  wearing one hat, and the fix is the one that gets less attention.
- **Tests that would fail without the change.** A test added alongside a fix should
  be demonstrably red before it. If a change cannot be tested, say so in the
  description and say why.
- **A description that explains the *why*.** The diff already says what changed.
  What it cannot say is what went wrong, what else you tried, and what you decided
  against.
- **No unrelated formatting.** A reformatted file hides the change inside it.
- **No tool attribution in commit messages.** A commit whose message carries an
  AI-assistant trailer such as `Co-Authored-By: Claude` or `Generated with Claude`
  fails the repository's checks. Write the message yourself.
- **An optional dependency says what guards its absence.** A `<dependency>` marked
  `<optional>true</optional>` is left out of every published jar, so a consumer may
  not have it. Put a comment directly above it that begins `guarded-by:` and names
  what makes the absence safe: a `@ConditionalOnClass` probe, a condition that is
  false without it, or another dependency that supplies it anyway. The repository's
  checks fail without that comment, and it is the one comment a pom must keep.

## Checks your pull request must pass

The `gate` workflow (`.github/workflows/gate.yml`) runs on every push and pull request. Each
check below must pass. Where a script runs the check, the command runs it the same way at the
repository root. The others are inline in gate.yml and run only there.

1. **Only grabdoc pushes.** On a push, any GitHub user other than grabdoc fails. Pull requests
   are not checked.
2. **No assistant trailer in a commit message.** Every commit message in the history is searched,
   ignoring case, for `Co-Authored-By: Claude`, `Claude-Session`, `Generated with Claude` and an
   `@anthropic.com>` address. File contents are not searched.
3. **No forbidden path.** These may not be added: `CLAUDE.md` and `.claude/` at any depth, and
   `.mcp.json`, `AGENTS.md`, `docs/`, `open-core/`, `manual-tests/` and `lead/` at the root.
4. **README.md exists and links to the website.** It must contain `dvarahq.com`.
5. **The product name is written DVARA.** A tracked text file fails if it has the name as a word
   with a capital D and the rest in lower case. A name with a letter, digit, `_` or `-` attached,
   as in a module name or a class name, is not matched. Only that mixed-case form is refused, but
   write DVARA in all prose.
6. **Only allow-listed documents ship inside a jar.** A `.md`, `.markdown`, `.adoc` or `.rst`
   file under a module's `src/main/resources` fails unless gate.yml lists it. The one entry is
   `dvara-gateway-policy/src/main/resources/com/dvarahq/policy/guardrail/vocab/SOURCES.md`.
7. **Every optional dependency says what guards its absence.** In each module's `pom.xml`, a
   `<dependency>` marked `<optional>true</optional>` needs a comment directly above it that
   contains `guarded-by:`. `lombok` is exempt.
8. **No commercial vocabulary.** The terms that gate.yml lists for the paid product fail in any
   tracked file. The names of the other build's modules fail in files under a `src/` folder.
9. **The READMEs name the current release.** `README.md`, the READMEs of the two starters and
   `charts/dvara-ai-gateway/README.md` may not quote an image tag, a Maven `<version>` or a Gradle
   coordinate other than the newest release tag the commit builds on. An image tag may also be
   `latest` or the major.minor stream. The check needs the release tags, so fetch them first.

   ```bash
   python3 scripts/check-readme-versions.py
   ```

10. **Every Java file carries the licence header.** Every tracked `.java` file, and every file of
    the Helm chart under `charts/`, has the Apache-2.0 header in its first 20 lines, and a Java
    file opens with `/*`. Name files after the command to check only those.

    ```bash
    python3 scripts/check-headers.py
    ```

11. **Every commit is signed off.** On a pull request, each commit that is not a merge needs a
    `Signed-off-by: Name <email>` line (see above).

The gate also runs the tests of its own scripts, which prove that each check can fail:

```bash
python3 -B scripts/test_readme_versions.py
python3 -B scripts/test_central_budget.py
python3 -B scripts/test_licence_checks.py
python3 -B scripts/test_third_party_notices.py
```

## Running one test

```bash
./mvnw -pl <module> -am test -Dtest=<Class> -Dsurefire.failIfNoSpecifiedTests=false
```

`-am` also builds the modules it depends on, and `-Dsurefire.failIfNoSpecifiedTests=false`
keeps those modules from failing because they have no test of that name.

## Modules

| Module | What it is |
|---|---|
| `dvara-providers` | DVARA Providers – the provider adapters (OpenAI, Anthropic, Gemini, Bedrock, Vertex AI and the others) and the mock provider, as a library with no auto-configuration |
| `dvara-gateway-config` | DVARA Gateway Config – the gateway.yaml format and its loader, bootstrap seeding, and the gateway's settings classes, as a library with no auto-configuration |
| `dvara-gateway-autoconfigure` | DVARA Gateway – Spring Boot auto-configuration |
| `dvara-gateway-core` | DVARA Gateway Core – interfaces, models, and extension points |
| `dvara-contract` | DVARA Contract – the MCP plane's domain types: servers, tools, sign-in, tasks and upstream access |
| `dvara-mcp-base` | The MCP tool sync guards, the scan report, the provenance settings and the STDIO pins, with no MCP client. |
| `dvara-common` | Shared gateway helpers: the data-plane condition, client disconnects, trusted certificates and scheduler gauges. |
| `dvara-security-base` | Who is acting, the actuator Bearer check and the mTLS rejection logging. |
| `dvara-policy-base` | The MCP policy conditions and their compiler. |
| `dvara-mcp-gateway` | The MCP plane: the filter chain, the tool registry, the upstream connectors, the auto-configuration and the web tier. |
| `dvara-a2a-gateway` | The A2A plane: the filter chain, agent discovery, tasks, streaming, the upstream connector, the auto-configuration and the web tier. |
| `dvara-gateway-policy` | DVARA Policy – policy engine, guardrails and PII detection, as a library with no auto-configuration |
| `dvara-gateway-policy-autoconfigure` | DVARA Policy auto-configuration – registers the policy engine, guardrails and PII detection from dvara-gateway-policy as Spring Boot beans |
| `dvara-gateway-runtime` | DVARA Gateway Runtime – the OpenAI-compatible /v1 request path as a library: controllers, dispatcher, governance filters and metrics |
| `dvara-gateway-server` | DVARA Gateway Server – the runnable gateway |
| `dvara-pii-detection` | DVARA PII Detection – regex and checksum PII detectors |
| `dvara-rate-limiting` | DVARA Rate Limiting – in-process token-bucket limiter and per-workspace limit resolver |
| `dvara-spring-boot-starter` | DVARA Spring Boot Starter – the governance engines, provider clients and routing for a Spring Boot application |
| `dvara-spring-boot-starter-gateway` | DVARA Spring Boot Starter Gateway – the governance engines plus the OpenAI-compatible /v1 endpoints for a Spring Boot application |

## How a release is cut

For maintainers.

A pushed version tag builds, tests, publishes the Maven artifacts, attaches the runnable jar to a
GitHub Release and publishes the image. Where the Maven artifacts go:

- **GitHub Packages, every release.** `https://maven.pkg.github.com/dvarahq/dvara-ai-gateway`. The release
  workflow publishes them with its own `GITHUB_TOKEN`, so this needs no secret. Reading them needs
  a token, even though the repository is public: GitHub asks for one for every Maven read. The
  README says how a user sets it up.
- **Maven Central, about once a month.** A release goes there as well only when the repository
  variable `PUBLISH_TO_CENTRAL` is `true` (Settings → Secrets and variables → Actions → Variables).
  Set it before that release is tagged and delete it once the release has run. The upload is
  released at once, and a version on Central can never be deleted or replaced, so for that release
  the tag is the point of no return.

Maven Central limits each organization's releases per calendar month (UTC): 7 releases, 1,000 files
and 80 MB, shared with every other project the organization publishes. So:

- A release candidate (`--rc`) is published to neither Maven repository. It gets the image and a
  GitHub prerelease with the runnable jar.
- The runnable jar (`-app.jar`, about 53 MB) is attached to the GitHub Release, not uploaded to
  either Maven repository. Snapshots still carry it.
- The budget is 4 releases a month, each at most 180 files and 15 MB. For a Central release,
  `scripts/cut-release.sh` shows how many releases this month has used, and release.yml measures
  the bundle (`scripts/central-budget.py`). A release that would go over is not uploaded to
  Central: it goes to GitHub Packages only, and the run shows a warning. For a release that must be
  on Central anyway, such as a security fix, tell central-support@sonatype.com first, then set the
  repository variable `CENTRAL_BUDGET_OVERRIDE` to the reason and cut the release. Delete the
  variable afterwards.

Unlike a version on Central, a version on GitHub Packages can be deleted from the package's page,
but a build that has already resolved it keeps its copy. To publish an existing tag to GitHub
Packages, for example one released before this, run **release** from the Actions tab with the tag
and `github-packages` ticked. A version that is there already is left as it is. That run also
rebuilds the tag's image and updates its GitHub Release, as a run for an existing tag always does.

`scripts/cut-release.sh` makes the tag. It opens a pull request that sets the version, waits for
the `build` and `gate` checks, squash-merges it and tags the merge commit. A second pull request
then names the release in the README and opens the next `-SNAPSHOT`. It only prints its plan
unless given `--execute`.

The same script runs from the Actions tab: **cut-release** → Run workflow, with the version, the
release-candidate number (blank for a final release), `next` (the version main opens at
afterwards, such as `1.14.0-SNAPSHOT`; blank means the next patch) and `confirm`. It plans
unless `confirm` is `execute`. The workflow needs a repository secret, `RELEASE_TOKEN`, and stops
at its first step without it. The job's own token cannot be used: a pull request or tag it pushes starts no other
workflow, so the checks would never run and nothing would be published. To create the token:

1. Signed in as grabdoc: Settings → Developer settings → Personal access tokens → Fine-grained
   tokens → Generate new token. The script refuses a token owned by anyone else.
2. Resource owner **dvarahq**. Repository access: **Only select repositories** → `dvarahq/dvara`.
   Choose the longest expiry allowed, and note the date.
3. Repository permissions:
   - **Contents: Read and write**: push the release branches and the tag, merge, and delete the
     branches after.
   - **Pull requests: Read and write**: open the two pull requests and squash-merge them.
   - Metadata: Read is added by GitHub. Nothing else. The repository is public, so the checks on
     each pull request and the workflow runs are read without a permission. No Workflows either,
     because the release commits change only the poms and the README.
4. If dvarahq requires approval of fine-grained tokens, an organisation owner approves it.
5. Add it to `dvarahq/dvara` as the repository secret `RELEASE_TOKEN` (Settings → Secrets and
   variables → Actions), or run `gh secret set RELEASE_TOKEN -R dvarahq/dvara`.
6. Check it with a plan run. The preflight must print `gh user: grabdoc`.

The rules on `main` must let the token's owner merge a pull request once `build` and `gate` pass;
the pull requests still need both checks green. When the token expires, the plan stops at the
`gh user` check; generate a new one with the same settings and replace the secret.

## Code of conduct

Participation is governed by the [Code of Conduct](CODE_OF_CONDUCT.md).

## Reporting a security issue

Do not open a public issue. See [SECURITY.md](SECURITY.md).

## Licence

By contributing you agree that your contributions are licensed under the
Apache Licence, Version 2.0.
