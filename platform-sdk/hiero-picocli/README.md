# hiero-picocli

In-repository copy of the [picocli](https://picocli.info) command line parser, used by the
command line tools in this repository (`swirlds-cli`, `yahcli`, `hedera-state-validator`,
`test-clients` rcdiff, `consensus-kb-freshness`).

## Provenance

- Upstream: https://github.com/remkop/picocli
- Version: 4.7.7 (tag `v4.7.7`, commit `5fcd4415a2cf834a12b4cb1e262a007beaa6b4af`)
- License: Apache License 2.0, copyright Remko Popma (see [LICENSE](LICENSE))

## What was copied and what was changed

- `src/main/java/org/hiero/picocli/CommandLine.java` — upstream `src/main/java/picocli/CommandLine.java`.
  - relocated from package `picocli` to `org.hiero.picocli`, so that it cannot clash with the
    original picocli library on a consumer's module path or class path;
  - Javadoc references to `AutoComplete` (not copied) changed from `{@link}` to `{@code}`.
  - System property names (`picocli.ansi`, `picocli.trace`, `picocli.usage.width`, ...) are
    unchanged, so the tools behave exactly as with the original library.
- `src/main/java/module-info.java` — module `org.hiero.picocli`, equivalent to upstream's
  `info.picocli` module descriptor (`exports`, `requires static java.sql`).
- `src/test/java/org/hiero/picocli/` — a few upstream tests (`ArgSplitTest`,
  `EndOfOptionsDelimiterTest`, `OptionMethodImplTest`, `ParentCommandTest`), relocated and
  migrated from JUnit 4 / System Rules to JUnit 5. `JUnit4Assert` keeps the upstream
  assertion calls unchanged.

Not copied: `AutoComplete`, the annotation processor (`picocli-codegen`), the other upstream
modules and the upstream build.

Each copied file keeps its original header and has a notice describing the modifications.

## Build settings

The copied sources are excluded from Spotless formatting and license-header replacement,
compile with the `exports` and `cast` lint checks disabled, and generate Javadoc without doclint.
See [build.gradle.kts](build.gradle.kts).

## Updating to a newer picocli release

1. Copy `src/main/java/picocli/CommandLine.java` from the new upstream tag.
2. Re-apply the changes listed above (package relocation of `package picocli;` and of the
   fully qualified `picocli.CommandLine` references, `AutoComplete` Javadoc links) and update
   the modification notice and the version/commit in this file.
3. Run `./gradlew :hiero-picocli:test` and the tests of the modules using it.
