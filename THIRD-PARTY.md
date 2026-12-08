# Third-party dependencies and their licences

This file records why the dependency tree is accepted: the licence audit, the dual-licensed dependencies
and the licence taken for each, and the data files that are not Maven dependencies. The complete, generated
list of every runtime dependency, with the NOTICE and licence texts they ship, is
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md); the build fails when that list is not current.

## Why this file exists

Until this scan the dependency tree had been checked **by artifact name only**. Names look uniformly
Apache-2.0 and MIT, and an MPL, CDDL, EPL or copyleft artifact with an innocuous name would not have
been noticed. Distributing one inside an Apache-2.0 artifact is cheap to fix now and impossible to
fix after a permanent Maven Central release.

## Result

No GPL-only, LGPL-only, AGPL, MPL or CDDL dependency is present, and **no dependency is missing
licence metadata** — the plugin reported no "unknown licence" entries in any module.

Four dependencies are copyleft-licensed and all four are **dual-licensed with a permissive or
exempted arm**, which is why they are accepted rather than removed:

| dependency | licences | why it is accepted |
|---|---|---|
| `ch.qos.logback:logback-classic` | EPL-2.0 **or** LGPL-2.1-only | taken under **EPL-2.0**. Used unmodified as a library; no LGPL obligation arises |
| `ch.qos.logback:logback-core` | EPL-2.0 **or** LGPL-2.1-only | as above |
| `jakarta.annotation:jakarta.annotation-api` | EPL-2.0 **or** GPL-2.0 **with Classpath Exception** | the Classpath Exception exists precisely so that linking does not propagate the GPL |
| `jakarta.servlet:jakarta.servlet-api` | EPL-2.0 **or** GPL-2.0 **with Classpath Exception** | as above |

The remaining non-Apache, non-MIT entries are permissive: EDL 1.0 and Eclipse Distribution
License 1.0 (both BSD-3 equivalents), BSD-2-Clause / CC0, and Public Domain.

## Bundled data files

Two token vocabularies ship as data inside `dvara-gateway-policy`, beside the code that reads them
(`com/dvarahq/policy/guardrail/vocab/`, with `SOURCES.md` giving each source URL and checksum):

| file | from | licence |
|---|---|---|
| `tekken.bin.gz` | Mistral AI's Tekken vocabulary (`tekken.json`, Mistral-Small-3.2-24B-Instruct-2506; the same bytes as mistral-common's `tekken_240911.json`) | Apache-2.0 |
| `deepseek-v3.bin.gz` | DeepSeek's V3 tokenizer (`tokenizer.json`, DeepSeek-V3-0324) | MIT; notice in `LICENSE-deepseek-v3.txt` beside it |

They are not Maven dependencies, so THIRD-PARTY-NOTICES.md does not list them.
