# Release Process for tus-java-server

This document outlines the steps required to publish a new release of `tus-java-server` to Maven Central.

## Prerequisites

To perform a release, ensure you have the following installed and configured locally:

1. **Java 17+**: Ensure the JDK is installed and the `JAVA_HOME` environment variable is set.
2. **Maven (`mvn`)**: Ensure Apache Maven is installed (3.3.x or higher).
3. **Sonatype Jira Account**: You must have a Sonatype account and be authorized to deploy to the `me.desair.tus` group ID on Maven Central.
4. **GitHub Access**: Write access to the [tomdesair/tus-java-server](https://github.com/tomdesair/tus-java-server) repository.
5. **GPG Key**: A personal GPG code signing key generated, published to a key server (e.g., `hkps://keyserver.ubuntu.com`), and configured locally. More info can be found here: https://central.sonatype.org/publish/requirements/gpg/
6. **Maven Settings (`settings.xml`)**:
   Generate your Sonatype Central Portal Token via the instructions at https://central.sonatype.org/publish/generate-portal-token/
   Then configure your Sonatype credentials and GPG profile in your `~/.m2/settings.xml` file:

   ```xml
   <settings>
     <servers>
       <server>
         <id>central</id>
         <username>YourSonatypeTokenUsername</username>
         <password>YourSonatypeTokenPassword</password>
       </server>
     </servers>
     <profiles>
       <profile>
         <id>gpg-profile</id>
         <properties>
           <gpg.useagent>true</gpg.useagent>
           <!-- If you have gpg2 instead, you can tell Maven to use it instead of 'gpg' by uncommenting the following -->
           <!--<gpg.executable>gpg2</gpg.executable>-->
         </properties>
       </profile>
     </profiles>
   </settings>
   ```

---

## Releasing with `just` (Recommended)

If you have [just](https://github.com/casey/just) installed, [`justfile`](../justfile) wraps the full pre-release verification, conformity, release validation, publishing, and cleanup steps.

Before starting, make sure you are on an up-to-date `master` branch (`git pull`) and have added the release section (e.g., `## [2.0.0]`) to [`CHANGELOG.md`](../CHANGELOG.md).

1. **Run pre-release quality, link, and Javadoc checks**:
   ```bash
   just check          # fmt check + mvn clean install (all UT & IT) + 90% per-file coverage
   just docs links     # offline Markdown link & anchor check (or `just docs links-all`)
   just docs javadoc   # verify Javadocs compile cleanly before GPG signing / staging
   ```

2. **(Optional) Run protocol conformity suites against the Spring Boot demo server**:
   ```bash
   # Terminal 1: builds SNAPSHOT and starts ../tus-java-server-spring-demo
   just demo

   # Terminal 2: runs Tus v1.0.0 + RUFH suites across Disk, S3, and Azure
   just conformity
   ```

3. **Validate the release (dry-run & SNAPSHOT deployment)**:
   ```bash
   just release validate
   ```
   This compiles the project, runs all tests, deploys the current `SNAPSHOT` with GPG signatures/sources/Javadocs, and runs a dry-run `mvn release:prepare`. Inspect the generated `pom.xml.tag` and `release.properties` files to verify the version changes look right.
   *(Note: if `scripts/release.py` updated the dependency version in [`README.md`](../README.md), commit that change before step 4 so the Git working tree is clean.)*

4. **Create and publish the release**:
   ```bash
   just release create
   ```
   This bumps the version in `pom.xml`, creates and pushes the Git tag, builds and deploys the signed release artifacts to Maven Central staging, and creates the GitHub Release with `.jar`, `-sources.jar`, `-javadoc.jar`, and `.pom` attached. You can pass flags such as `-y`, `--release-version`, `--tag`, or `--next-dev-version` directly after `create`.

5. **Clean up local release files**:
   ```bash
   just release clean
   ```
   Removes all temporary Maven release files (`release.properties`, `pom.xml.tag`, `pom.xml.releaseBackup`, `pom.xml.next`, etc.) from your local working directory.

6. **Verify and publish on Sonatype Central Portal**:
   Complete the final manual check and click **Publish** at [https://central.sonatype.com/publishing/deployments](https://central.sonatype.com/publishing/deployments) (see [Verify and Release on Sonatype Central Portal](#6-verify-and-release-on-sonatype-central-portal) below).

---

## Automated Release (Python Script)

You can also invoke the underlying Python script directly at `scripts/release.py`. The release runs in two stages:

1. **Validation Run (Dry-Run & SNAPSHOT deployment)**:
   ```bash
   python3 scripts/release.py validate
   ```
   This compiles the project, runs tests, deploys the `SNAPSHOT` version to Sonatype, and runs a dry-run release simulation.

2. **Actual Release**:
   ```bash
   python3 scripts/release.py release
   ```
   This performs the actual version bump, tags the SCM repository, deploys the release artifacts to Maven Central staging, and creates a GitHub Release attaching the `.pom`, `.jar`, `-sources.jar`, and `-javadoc.jar` files.

You can append `-y` or `--yes` to bypass version verification prompts and use the auto-proposed versions.

---

## Manual Stages of the Release

Below are the step-by-step instructions to release a new version manually.

### 1. Verification and Snapshot Deployment (Optional but Recommended)

Before cutting a release, make sure the project builds properly and that you can successfully deploy a SNAPSHOT version.

```bash
export GPG_TTY=$(tty)
mvn clean install
mvn clean deploy -P release
```

- **`mvn clean install`**: Compiles the project, runs all unit and integration tests, and installs the snapshot into your local Maven repository.
- **`mvn clean deploy -P release`**: Deploys the current SNAPSHOT version to the Sonatype snapshot repository. Using `-P release` ensures that the Javadoc JARs, Source JARs, and GPG signatures are generated and tested before the real release.

### 2. Dry Run the Release

Always perform a dry run first to verify that the versions will be bumped correctly and that there are no issues with the POM structure.

```bash
export GPG_TTY=$(tty)
mvn release:clean
mvn release:prepare -DdryRun=true -Dresume=false -P release
```

- **`mvn release:clean`**: Cleans up any leftover release files (e.g., `release.properties`, backup POMs) from previous interrupted runs.
- **`mvn release:prepare -DdryRun=true`**: Simulates the release process. You will be prompted to enter:
  - The release version (e.g., `1.0.0`)
  - The SCM tag name (e.g., `tus-java-server-1.0.0` or `1.0.0`)
  - The next development version (e.g., `1.1.0-SNAPSHOT`)

*No changes are committed to Git during a dry run.*

### 3. Prepare the Actual Release

If the dry run was successful and the generated POM files (`pom.xml.tag`) look correct, clean up the dry run files and proceed with the actual prepare phase.

```bash
mvn release:clean
mvn release:prepare -Dresume=false -P release
```

> **Warning:** You *must* run `mvn release:clean` to remove the dry run files before running `release:prepare` for real!

- **`mvn release:prepare -Dresume=false -P release`**: This step will:
  1. Remove `-SNAPSHOT` from the version in `pom.xml`.
  2. Commit the modified POM.
  3. Tag the code in Git with the specified release tag.
  4. Bump the version to the next development snapshot (e.g., `1.1.0-SNAPSHOT`).
  5. Commit the new development POM.
  6. Push the commits and the tag to the remote GitHub repository.

*(Note: Ensure your local `master` branch is up to date with `git pull` before running this, so you don't run into push conflicts).*

### 4. Perform the Release

Once the release is prepared and tagged in Git, build the tagged release and upload the artifacts to the Sonatype staging repository.

```bash
mvn release:perform -P release
```

- **`mvn release:perform -P release`**: This command checks out the newly pushed release tag into the `target/checkout` directory, builds the project, generates Javadocs and Source JARs, signs the artifacts with GPG, and deploys them to the Maven Central Staging repository (`central`).

### 5. Final Cleanup

After the release is successfully deployed to staging, clean up the temporary release files in your working directory.

```bash
mvn release:clean
```

### 6. Verify and Release on Sonatype Central Portal

Finally, log into Sonatype Central Portal to verify and officially publish the staged deployment to Maven Central:

1. Go to [https://central.sonatype.com/publishing/deployments](https://central.sonatype.com/publishing/deployments)
2. Find the deployment based on the ID printed during the release process. It should have status `Validated`.
3. Open the `Component Files` section. Verify the POM versions and the presence of `.jar`, `-javadoc.jar`, `-sources.jar`, and their `.asc` signatures.
4. If everything looks correct, click the **Publish** button in the top menu to publish the release to Maven Central.
5. The status of the deployment will transition to `Publishing` and complete within a few minutes. *(Note: It may take a few hours for the artifacts to sync across global CDN edges and appear on search.maven.org).*
6. If anything went wrong during your verification, click **Drop** instead, fix the issue in the codebase, and restart the release process.
