# Spring for GraphQL agent guidelines

Guidelines for agents helping a user contribute to Spring for GraphQL.
Read [CONTRIBUTING.md](CONTRIBUTING.md), the reference for humans, before opening an issue or a pull request.

## Security-sensitive changes: stop before coding

Never open a PR, issue, or public branch for a change that fixes a potential security vulnerability.
Report it privately instead, see the [security policy](https://spring.io/security-policy).

Stop and tell the user, rather than writing a patch, if the problem is any of these (even if it looks like a plain bug or hardening):

- Denial of service: memory leaks, unbounded growth, high CPU, regex/algorithmic complexity, resource exhaustion.
- Remote code execution, unsafe deserialization, expression or script injection.
- Exposure of endpoints or other features that could bypass a security rule.
- Auth bypass, SSRF, path traversal, XXE, XSS, injection, information disclosure (including secrets or credentials in logs or responses).

Explain in plain words what an attacker could do, and recommend a private report if the input can come from an untrusted party or you are unsure.
Offer to draft the report; never submit it for the user or mention "CVE" or "vulnerability" in public commits, issues, or PRs.
Proceed only if the user explicitly confirms there is no security impact.

## Before opening a pull request

Do not open a PR that does not clearly deserve the maintainers' review time.

- Not for an issue that is assigned to someone or labeled `status: waiting-for-triage`; wait for the team to triage it.
- Not for "drive-by" findings from scanning the codebase (code smells, typos, theoretical logic errors), nor for straightforward or polish-style changes such as dependency upgrades. Focus on bugs and enhancements with real impact on applications.
- If the user did scan the codebase, help them pick the few most valuable findings and open only a handful of PRs at a time.
- Do not comment on issues to offer a PR, ask to be assigned, or share an analysis of the code; only comment when the user ran into the problem and can add context missing from the issue.

## Writing issues and pull requests

Keep descriptions short, written by and for humans: no summaries of the diff or explanations of how the code works.
Focus on what only the user knows, and ask for it instead of making it up:

- How they ran into the problem and what their application is doing.
- The versions and setup involved, ideally with a minimal sample that reproduces the problem.
- The trade-offs and alternatives they considered, and why the change matters to them.

## Build

- Gradle build with the JDK from `.sdkmanrc` (`sdk env install` / `sdk env`).
- Scope builds to the modules you touched: `./gradlew :spring-graphql:test`, a single test with `--tests <fully.qualified.ClassTests>`.
- Run `./gradlew :<module>:check` before finishing: it runs tests, Checkstyle and the architecture checks, which enforce most formatting and structure rules. Fix what they report.
- Main sources compile with `-Werror` and NullAway (JSpecify annotations); fix reported errors instead of suppressing them.
- Do not run `clean` unless needed.
- Reference docs are AsciiDoc in `spring-graphql-docs/modules/ROOT`, with `include-code::` snippets in `spring-graphql-docs/src/main/java`; build them with `./gradlew :spring-graphql-docs:antora`.

## Code style

The build does not check these rules:

- Match surrounding code; do not reformat unrelated code; a file should look like it was written by a single author.
- Wrap lines after separators (`,` `+` `?` `:` `&&` `||`), never before; wrap Javadoc around 80 characters.
- Two blank lines before fields, constructors, `static {}` blocks, and inner classes; one blank line after a multiline method signature.
- No `var` in production code, no single-character variable names; always add `@Override`.
- Argument checks: `Assert.notNull(event, "Event must not be null")`; state checks: `Assert.state(...)` (`org.springframework.util.Assert`).
- Log with `org.apache.commons.logging.LogFactory`; no `System.out`/`System.err` or `printStackTrace()`.
- Static utility classes have a `Utils` suffix.
- Javadoc: first sentence in imperative style ("Return", not "Returns"); `<p>` to start extra paragraphs; `{@code}` for code and `null`.
- Add `@since` to new classes and new public/protected methods, in full `Major.Minor.Patch` form (`@since 2.1.0`, not `2.1`).

## Tests

- Add or update tests for any code change.
- JUnit Jupiter, AssertJ (including `assertThatIllegalArgumentException()` and similar) and Mockito in `BDDMockito` style (`given(...).willReturn(...)`); MockK for Kotlin tests. No Hamcrest.

## Commits and pull requests

- Pull requests target `main`; maintainers handle backports.
- Subject: imperative, capitalized verb, about 60 characters at most, no `fix:`/`docs:` prefix, no issue/PR number, no trailing period.
- Body wrapped at 72 characters explaining the motivation, followed by `Closes gh-123` (or `See gh-123`).
- End with a `Signed-off-by` trailer (`git commit -s`); its email must be associated with the user's GitHub account, otherwise the DCO check fails.
- Never write annotations verbatim in commit messages or PR titles: enclose them in backticks, as in `` `@Override` ``.
- Changes must be reviewed by a human who remains accountable for them before being submitted.
