# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Questioner is an educational testing/validation framework for programming questions, primarily written in Kotlin with TypeScript components. It uses date-based versioning (YYYY.M.minor).

## Key Commands

### Building and Testing

**Kotlin/Java (root directory):**
```bash
./gradlew build        # Build entire project
./gradlew test         # Run all tests
./gradlew clean        # Clean build artifacts
./gradlew dependencies # Show dependency tree
```

**TypeScript/JavaScript (js/ directory):**
```bash
cd js
bun install           # Install all workspace dependencies
cd <package>          # types, output or mongodb; the scripts are per package
bun run build         # Build the package
bun run check         # Run depcheck, prettier, eslint, type checking, and build
bun run prettier      # Format code
bun run eslint        # Lint code
bun run tsc           # Type check without emitting
```

The three packages (`@cs124/questioner-types`, `-output`, `-mongodb`) are versioned and published
together. Bump `version` in all three, and the `@cs124/questioner-types` references in the other
two, then publish `types` first, since the others name it: `bun publish --otp <code>` in each
package directory.

`@cs124/questioner-mongodb` takes `mongodb` as a peer dependency, so it uses its consumer's driver.
Do not add `mongodb` to its own dependencies or devDependencies: Bun installs a `file:` dependency's
devDependencies too, and a second driver copy makes the consumer's `Collection` fail to type-check
against the package's. The workspace root's devDependency is what builds it.

### Publishing

```bash
./gradlew publish             # Full Maven Central release: publish, close, and release the staging repository
./gradlew publishToMavenLocal # Publish to the local Maven repository for testing
```

Before releasing, bump `version` in the root `build.gradle.kts` and the `org.cs124.questioner.settings`
version in `plugin-fixtures/settings.gradle.kts` to match.

### Running a Single Test

For Kotlin tests:
```bash
./gradlew test --tests "TestClassName.testMethodName"
```

## Architecture

The project follows a multi-module structure:

- **lib/**: Core library with question validation logic
  - Main classes: `Question`, `TestQuestion`, `Validator`, `TestResults`
  - Uses Jeed for Java/Kotlin code execution

- **plugin/**: Gradle plugin for question management
  - Contains ANTLR grammars for Java/Kotlin parsing
  - Tasks: `CollectQuestions`, `GenerateQuestionTests`, `PublishQuestions`

- **server/**: REST API server
  - MongoDB integration for data storage
  - Dockerized deployment

- **js/**: TypeScript packages using Bun workspaces
  - types: Shared TypeScript definitions
  - output: Output formatting utilities
  - mongodb: Database integration

## Key Patterns

- **Serialization**: Moshi for JSON serialization with Kotlin data classes
- **Testing**: Kotest framework with JUnit Platform
- **Monorepo**: Bun workspaces for JavaScript packages
- **Containerization**: Docker for server components
- **JVM Settings**: Uses Java 21 with preview features enabled for testing

## Important Notes

- The project extensively uses JVM flags for testing including security manager and preview features
- Version updates should follow YYYY.M.minor format in root build.gradle.kts
- TypeScript code uses strict type checking

### The kotlin-compiler-embeddable warning is expected

Builds that apply the questioner Gradle plugin get this from the Kotlin Gradle plugin:

> `org.jetbrains.kotlin:kotlin-compiler-embeddable` Artifact Present in Build Classpath

It is structural, not a mistake, and there is nothing to fix. `lib`'s `Question` model is
jeed-typed by design (`Features`, `LineCounts`, `MutatedSource`), the plugin reads that model, and
Gradle plugins run in the build JVM, so jeed and its compiler land on the build classpath.

Do not spend time trying to remove it:

- Kotlin documents no property to suppress the warning. The only remedy it offers plugin authors is
  running compiler classes in an isolated classloader, which does not help here: isolating the two
  files that use jeed directly (`parse/ParseJava.kt`, `parse/ParseKotlin.kt`) would not remove the
  artifact, because eleven other files use `Question`.
- Making the model jeed-free is not viable. `MutatedSource` extends jeed's `Source` and its
  `formatted()` calls `googleFormat()`/`ktFormat()`, so a jeed-free model means reimplementing part
  of jeed inside questioner and keeping it in sync.

The hazard it warns about—two `kotlin-compiler-embeddable` versions sharing a classloader, jeed's
against whatever the consumer's Kotlin Gradle plugin bundles—has not caused trouble, and validation
already runs in forked JVMs where the heavy compilation happens.

## Dependency Management

- Always specify exact dependencies in package.json files, avoiding ~ or ^ version prefixes
- To check for available dependency updates, run: `./gradlew dependencyUpdates`
  - This uses the [ben-manes versions plugin](https://github.com/ben-manes/gradle-versions-plugin) and only reports stable releases
- Other dependency updates (Kotlin, Ktor, KSP, etc.) should be applied when available
