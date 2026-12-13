# Contributing

This library comes without any warranty and is released under a [MIT license](https://github.com/tomdesair/tus-java-server/blob/master/LICENSE). If you encounter any bugs or if you have an idea for a useful improvement you are welcome to [open a new issue](https://github.com/tomdesair/tus-java-server/issues) or to [create a pull request](https://github.com/tomdesair/tus-java-server/pulls) with the proposed implementation. Please note that any contributed code needs to be accompanied by automated unit and/or integration tests and comply with the [defined code-style](#code-style).

Useful guides:
- [Architecture guide](docs/ARCHITECTURE.md)
- [Testing guide](docs/TESTING.md) and coverage checks
- [Protocol conformity testing](docs/CONFORMITY_TESTING.md)
- [Release process](docs/RELEASE.md)

## System Architecture & Where to Contribute

Before proposing design changes or implementing new features, please read the **[Architecture Guide](docs/ARCHITECTURE.md)**. It provides a complete overview of:
- The single facade service class (`TusFileUploadService`) and the dual-protocol extension pipeline.
- How core business logic is encapsulated in `RequestValidator` and `RequestHandler` implementations.
- The pluggable storage architecture (including both lease-based and legacy file-lock-based disk implementations, S3, and Azure Blob).
- The `AbstractLeaseLockingService` framework for distributed lease-based locking and lock contention handling.
- The contributor blueprint mapping common extension scenarios to the right packages and classes.

## Branching Strategy

Any new feature, bugfix, or improvement should be developed in a separate branch that starts with either `feature/` or `bugfix/` and has a meaningful, concise name (e.g., `feature/lock-contention-resolution` or `bugfix/fix-upload-timeout`).

## Quick Commands (`just`)

If you have [just](https://github.com/casey/just) installed, the repository's [`justfile`](justfile) wraps the common Maven and Python workflows into short commands:

```bash
just                  # List all available commands
just build            # Compile, run all unit & integration tests, and install to ~/.m2
just build skip-tests # Compile and install without running tests
just fmt              # Auto-format Java sources (Google Java Style)
just fmt check        # Check Java formatting without modifying files
just test             # Run all unit and integration tests (mvn clean verify)
just test unit        # Run fast offline unit tests (*Test.java)
just test it          # Run Testcontainers integration tests (IT*) only
just cov              # Check consolidated UT + IT JaCoCo coverage (90% per-file limit)
just cov diff         # Check coverage of modified lines against master
just check            # Full pre-PR gate: fmt check + build + coverage check
```

Maven-based `just` recipes display normal Maven build and test output by default; pass `-q` / `--quiet` after the command name (e.g., `just build -q`) for quiet output.

The sections below document the underlying `mvn` and `python3` commands if you prefer running them directly.

## Code Style

All pull requests must follow [Google Java Style 2.0](https://github.com/google/google-java-format) (`google-java-format` 2.0.0), enforced via [Spotless](https://github.com/diffplug/spotless). Running Spotless / `google-java-format` 2.0 locally requires **JDK 21+** at runtime (while library compilation targets Java 17). To verify if the code style is correct run:

```bash
mvn -P codestyle com.diffplug.spotless:spotless-maven-plugin:check
```
*(or `just fmt check`)*

To reformat your code run:

```bash
mvn -P codestyle com.diffplug.spotless:spotless-maven-plugin:apply
```
*(or `just fmt`)*

Or if you have Python 3, you can also use [pre-commit](https://pre-commit.com) to format and check links automatically before every commit:

```bash
pip install pre-commit
pre-commit install
```

### IDE Setup (Google Java Style 2.0)

#### VS Code
1. Install the `google-java-format` `2.0.0` CLI locally:
   - **macOS / Linux (Homebrew)**:
     ```bash
     brew install google-java-format   # or: brew upgrade google-java-format
     google-java-format --version      # verify 2.0.0
     ```
   - **Other platforms / manual install**: Download the native binary or `google-java-format-2.0.0-all-deps.jar` from [google-java-format Releases](https://github.com/google/google-java-format/releases).
2. Install the [`ilkka.google-java-format`](https://marketplace.visualstudio.com/items?itemName=ilkka.google-java-format) VS Code extension, which delegates directly to your local `google-java-format` binary so editor formatting matches Spotless and CI exactly.
3. Add the following to your VS Code User `settings.json` (adjust `google-java-format.executable-path` to the output of `which google-java-format`, e.g., `/opt/homebrew/bin/google-java-format` on Apple Silicon macOS):
   ```json
   {
     "[java]": {
       "editor.defaultFormatter": "ilkka.google-java-format",
       "editor.formatOnSave": true,
       "editor.codeActionsOnSave": {
         "source.organizeImports": "never"
       }
     },
     "google-java-format.executable-path": "/opt/homebrew/bin/google-java-format",
     "java.format.enabled": false
   }
   ```
   Disabling `"java.format.enabled"` and setting `"source.organizeImports": "never"` prevents Red Hat's Eclipse JDT LS from fighting with `google-java-format` 2.0's layout engine and import ordering.

#### IntelliJ IDEA
Install or update the official [google-java-format plugin](https://plugins.jetbrains.com/plugin/8527-google-java-format) (`2.0.x`), enable it under **Settings → google-java-format Settings** (Google Java Style), and configure any required JVM `--add-exports` options documented on the plugin page if running on an older IDE runtime.

#### Git Blame
To ignore bulk reformatting commits when inspecting history locally, configure Git to use [`.git-blame-ignore-revs`](.git-blame-ignore-revs):

```bash
git config blame.ignoreRevsFile .git-blame-ignore-revs
```

## Running Tests & Verifying Coverage

### 1. Fast Offline Unit Tests
Unit tests run in isolation without external dependencies or containers:
```bash
mvn test -q
```

### 2. Integration Tests (Testcontainers)
Integration tests verify end-to-end storage, distributed locking, and protocol flows against local Testcontainers instances (RustFS for S3, Azurite for Azure Blob):
```bash
mvn verify -q
```
> **Container Runtime**: Integration tests automatically spin up and manage container lifecycles via Testcontainers using either **Podman** or **Docker**. No manual container startup is required. If no container runtime is running, integration tests are gracefully skipped.

### 3. Code Coverage Gate
Verify that modified code meets the required unit test coverage threshold (default: 90% per file):
```bash
python3 scripts/check-coverage.py --per-file-limit 90
```
