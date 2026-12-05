# Security policy

## Supported versions

| Version | Security fixes |
|---|---|
| latest 0.x release | ✓ |
| older releases | ✗ — upgrade to the latest release |

Only the latest release receives fixes; there are no backports.

## Reporting a vulnerability

Please do **not** report a suspected vulnerability in a public issue, discussion or pull request.

Report it privately instead, through GitHub's private vulnerability reporting:
**[Security → Report a vulnerability](https://github.com/koryki-java/measures/security/advisories/new)**.
Only the maintainer can see the report.

A report is easiest to act on when it names:

- the affected artifact and version (e.g. `ai.koryki.measures:koryki-measures:0.5.0`) or commit,
- what an attacker can achieve, and under which conditions,
- the steps, or a file, to reproduce it,
- whether and when you intend to disclose it yourself.

## What happens next

- **Acknowledgement** that the report arrived.
- **Assessment** of whether the vulnerability is confirmed, and how severe it is (CVSS).
- **Fix and advisory** for a confirmed vulnerability. Reporters are credited unless they prefer not to be.
- **Coordinated disclosure:** details become public once the fix is released, and after 90 days at
  the latest.

The project is maintained by one person only; sorry, no guaranteed response times.

## Scope

This repository publishes `ai.koryki.measures:koryki-measures`, a Java library. It reads a measure
catalog (a JSON file beside a koryki catalog) and rewrites KQL text that contains `agg()` into KQL
text without it. It opens no database connection and runs no SQL; the rewritten KQL is rendered to SQL
by [koryki-java/core](https://github.com/koryki-java/core).

**In scope:**

- **A rewrite that does something the query did not ask for.** A measure catalog, an expression or a
  query that makes the rewriter emit KQL reaching beyond what was written: a name, a literal or an
  expression of a measure that leaves its place in the generated text. The rewriter builds KQL by
  text, so this is the worst thing the project can get wrong.
- **Catalog and query handling.** A crafted measure file or query that makes the loader read or write
  outside its resources, or that exhausts memory or time out of proportion to its size.
- **The build and release process**, where a weakness could let someone alter a published artifact.

**Out of scope:**

- vulnerabilities in the software that renders or runs the rewritten KQL — report them to
  [koryki-java/core](https://github.com/koryki-java/core), which is also where a bug in the rendered
  SQL belongs,
- vulnerabilities in the databases and drivers a consumer connects to, or in the JDK and Gradle —
  report them upstream; this project updates once a fixed version exists,
- the rights of the database account a consumer uses: a query runs with exactly those, and no library
  can lower them,
- the sample data of the test corpora, which is fictional, and the fixtures in
  [koryki-java/northwind](https://github.com/koryki-java/northwind),
  [koryki-java/tpcds](https://github.com/koryki-java/tpcds) and
  [koryki-java/scott](https://github.com/koryki-java/scott).

## How releases are protected

- **Signed releases from CI only.** Release artifacts are built, signed with PGP and uploaded by the
  release workflow in GitHub Actions; a release tag must match the version in `gradle.properties`,
  and Maven Central rejects unsigned uploads. The signing key is the ed25519 key
  `DBB3 44DB C587 AA7A 8A3B  7BB2 334E 2F44 3522 85EC`, published on keys.openpgp.org — see
  [Verifying a download](#verifying-a-download).
- **Secrets stay in the release workflow.** The signing key and the Maven Central credentials are
  GitHub secrets used only by the release workflow, which pull requests do not trigger.
- **Least privilege.** All workflows run with a read-only repository token.
- **Pinned build tool.** The Gradle wrapper pins the distribution's SHA-256, and every workflow checks
  `gradle-wrapper.jar` against Gradle's published checksums before running it.
- **Maintained dependencies.** Dependabot proposes updates for Gradle dependencies and GitHub Actions
  weekly.
- **Secrets kept out of the repository.** The `githooks/pre-push` hook rejects a push that carries a
  credential, GitHub's push protection rejects one server-side, and the `Secret scan` workflow runs
  gitleaks over the whole history on every push and once a week.
- **A record of what was tested.** `docs/verification/<version>.md` names the commit, the pinned
  versions and the corpus commits a release was tested against, and is written by `./gradlew verify`.
- **An SBOM with every release,** signed with it: `koryki-measures-<version>-cyclonedx.json`.
- **Stable archives.** Jars carry no build host, user name or timestamp in their manifest.

## Verifying a download

Every file on Maven Central has a signature next to it, the same name with `.asc` appended. To check
a jar against the release key:

```
# 1. Fetch the key once, by its full fingerprint -- not by name or short ID, which anyone can imitate.
gpg --keyserver hkps://keys.openpgp.org --recv-keys DBB344DBC587AA7A8A3B7BB2334E2F44352285EC

# 2. Download the jar and its signature.
curl -O https://repo1.maven.org/maven2/ai/koryki/measures/koryki-measures/0.5.0/koryki-measures-0.5.0.jar
curl -O https://repo1.maven.org/maven2/ai/koryki/measures/koryki-measures/0.5.0/koryki-measures-0.5.0.jar.asc

# 3. Verify.
gpg --verify koryki-measures-0.5.0.jar.asc koryki-measures-0.5.0.jar
```

The jar is genuine when gpg reports `Good signature` **and** the line `using EDDSA key` shows
`DBB344DBC587AA7A8A3B7BB2334E2F44352285EC`. The warning that the key "is not certified with a trusted
signature" is expected: it only means you have not signed the key yourself. What ties the key to this
project is the fingerprint, stated here in the repository, so that faking a release would take both a
forged key and a change to this file. `BAD signature` means the file changed after it was signed; do
not use it.

A Gradle build can do this check on every build through
[dependency verification](https://docs.gradle.org/current/userguide/dependency_verification.html)
with `<verify-signatures>true</verify-signatures>`: add the key to `<trusted-keys>` in
`gradle/verification-metadata.xml`.

```xml
<trusted-key id="DBB344DBC587AA7A8A3B7BB2334E2F44352285EC" group="ai.koryki.measures"/>
```
