# Developer task runner for tus-java-server (https://github.com/casey/just)
# Run `just` to list all available commands.

set shell := ["bash", "-euo", "pipefail", "-c"]

mvn := "mvn"
python := "python3"

alias cov := coverage

# List all available recipes
[private]
default:
    @just --justfile "{{ justfile() }}" --list --unsorted

# ---------------------------------------------------------------------------
# Build & Setup
# ---------------------------------------------------------------------------

# Build and install to ~/.m2: all (default, runs all tests) | skip-tests
[group('build')]
build mode='all':
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ mode }}" in
        all)        {{ mvn }} clean install -q ;;
        skip-tests) {{ mvn }} clean install -DskipTests -q ;;
        *)
            echo "Unknown build mode '{{ mode }}'. Expected: all or skip-tests." >&2
            exit 1
            ;;
    esac

# Clean Maven build output (target/)
[group('build')]
clean:
    {{ mvn }} clean -q

# Install pre-commit Git hooks (Google Java Format, Lychee, whitespace checks)
[group('build')]
hooks:
    pre-commit install

# ---------------------------------------------------------------------------
# Testing & Coverage
# ---------------------------------------------------------------------------

# Run tests: all (default) | unit [pattern] | it [pattern]
[group('test')]
test suite='all' pattern='':
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ suite }}" in
        all)
            {{ mvn }} clean verify -q
            ;;
        unit)
            if [ -n "{{ pattern }}" ]; then
                {{ mvn }} test -Dtest="{{ pattern }}" -q
            else
                {{ mvn }} test -q
            fi
            ;;
        it)
            # Skip Surefire via -Dtest=none while keeping Failsafe strict and preserving the
            # pre-integration-test lifecycle phase that sets JaCoCo's failsafeArgLine.
            if [ -n "{{ pattern }}" ]; then
                {{ mvn }} verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test="{{ pattern }}" -q
            else
                {{ mvn }} verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -q
            fi
            ;;
        *)
            echo "Unknown test suite '{{ suite }}'. Expected: all, unit, or it." >&2
            exit 1
            ;;
    esac

# Check JaCoCo coverage: check [filter] [per_file=90] | diff [branch=master] [limit=93]
[group('test')]
[positional-arguments]
coverage mode='check' *args:
    #!/usr/bin/env bash
    set -euo pipefail
    mode="$1"
    shift
    case "${mode}" in
        check)
            filter="${1:-}"
            per_file="${2:-90}"
            if [ -n "${filter}" ]; then
                {{ python }} scripts/check-coverage.py --per-file-limit "${per_file}" --filter "${filter}"
            else
                {{ python }} scripts/check-coverage.py --per-file-limit "${per_file}"
            fi
            ;;
        diff)
            branch="${1:-master}"
            limit="${2:-93}"
            {{ python }} scripts/check-coverage.py --compare-branch "${branch}" --limit "${limit}"
            ;;
        *)
            echo "Unknown coverage mode '${mode}'. Expected: check or diff." >&2
            exit 1
            ;;
    esac

# ---------------------------------------------------------------------------
# Code Quality & Docs
# ---------------------------------------------------------------------------

# Java code style (Google Java Format): apply (default) | check
[group('quality')]
fmt mode='apply':
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ mode }}" in
        apply) {{ mvn }} -P codestyle com.spotify.fmt:fmt-maven-plugin:format -q ;;
        check) {{ mvn }} -P codestyle com.spotify.fmt:fmt-maven-plugin:check -q ;;
        *)
            echo "Unknown fmt mode '{{ mode }}'. Expected: apply or check." >&2
            exit 1
            ;;
    esac

# Docs & API checks: links (offline) | links-all (external) | javadoc
[group('quality')]
docs action='links':
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ action }}" in
        links)     lychee --config lychee.toml --offline README.md CONTRIBUTING.md CHANGELOG.md 'docs/**/*.md' ;;
        links-all) lychee --config lychee.toml README.md CONTRIBUTING.md CHANGELOG.md 'docs/**/*.md' ;;
        javadoc)   {{ mvn }} javadoc:javadoc -q ;;
        *)
            echo "Unknown docs action '{{ action }}'. Expected: links, links-all, or javadoc." >&2
            exit 1
            ;;
    esac

# Full pre-PR verification gate: fmt check + build (all tests) + 90% per-file coverage
[group('quality')]
check: (fmt 'check') build (coverage 'check')

# ---------------------------------------------------------------------------
# Protocol Conformity Testing
# ---------------------------------------------------------------------------

# Run conformity suites: all (default) | tus | rufh (backend: all|disk|s3|azure)
[group('conformity')]
conformity suite='all' backend='all' base_url='http://localhost:8080':
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ suite }}" in
        all)
            just --justfile "{{ justfile() }}" _run-conformity scripts/tus_conformity_test.py "{{ backend }}" "{{ base_url }}"
            just --justfile "{{ justfile() }}" _run-conformity scripts/rufh_conformity_test.py "{{ backend }}" "{{ base_url }}"
            ;;
        tus)  just --justfile "{{ justfile() }}" _run-conformity scripts/tus_conformity_test.py "{{ backend }}" "{{ base_url }}" ;;
        rufh) just --justfile "{{ justfile() }}" _run-conformity scripts/rufh_conformity_test.py "{{ backend }}" "{{ base_url }}" ;;
        *)
            echo "Unknown conformity suite '{{ suite }}'. Expected: all, tus, or rufh." >&2
            exit 1
            ;;
    esac

# Build SNAPSHOT (skip tests), package, and launch sibling Spring Boot demo server for conformity testing
[group('conformity')]
demo max_size='1024' demo_dir='../tus-java-server-spring-demo': (build 'skip-tests')
    #!/usr/bin/env bash
    set -euo pipefail
    if [ ! -d "{{ demo_dir }}" ]; then
        echo "Demo repository not found at '{{ demo_dir }}'." >&2
        echo "Clone https://github.com/tomdesair/tus-java-server-spring-demo or pass demo_dir=<path>." >&2
        exit 1
    fi
    cd "{{ demo_dir }}"
    {{ mvn }} clean package -DskipTests -q
    jar_file=$(find spring-boot-rest/target -maxdepth 1 -name 'spring-boot-rest-*.jar' ! -name '*.original' | head -n 1)
    if [ -z "${jar_file}" ]; then
        echo "Could not locate packaged spring-boot-rest JAR in {{ demo_dir }}/spring-boot-rest/target." >&2
        exit 1
    fi
    echo "Starting Spring Boot demo server (${jar_file}) with max-upload-size={{ max_size }}..."
    # Running from the demo repository root lets spring.config.import in application.properties
    # automatically load spring-boot-rest/src/main/resources/application.properties.local if present.
    exec java -jar "${jar_file}" --tus.server.max-upload-size="{{ max_size }}"

[private]
_run-conformity script backend base_url:
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ backend }}" in
        all)   endpoints=("/test/api/upload" "/test-s3/api/upload" "/test-azure/api/upload") ;;
        disk)  endpoints=("/test/api/upload") ;;
        s3)    endpoints=("/test-s3/api/upload") ;;
        azure) endpoints=("/test-azure/api/upload") ;;
        *)
            echo "Unknown backend '{{ backend }}'. Expected: all, disk, s3, or azure." >&2
            exit 1
            ;;
    esac
    for ep in "${endpoints[@]}"; do
        echo "======================================================================"
        echo " Running {{ script }}: {{ base_url }}${ep}"
        echo "======================================================================"
        {{ python }} "{{ script }}" --url "{{ base_url }}${ep}"
    done

# ---------------------------------------------------------------------------
# Release & Spec Maintenance
# ---------------------------------------------------------------------------

# Release tasks: validate [*args] | create [*args] | clean
[group('release')]
[positional-arguments]
release action *args:
    #!/usr/bin/env bash
    set -euo pipefail
    action="$1"
    shift
    case "${action}" in
        validate) {{ python }} scripts/release.py validate ${@+"$@"} ;;
        create)   {{ python }} scripts/release.py release ${@+"$@"} ;;
        clean)    {{ mvn }} release:clean -q ;;
        *)
            echo "Unknown release action '${action}'. Expected: validate, create, or clean." >&2
            exit 1
            ;;
    esac

# IETF specification tasks: rufh-check [baseline=12]
[group('spec')]
spec action='rufh-check' baseline='12':
    #!/usr/bin/env bash
    set -euo pipefail
    case "{{ action }}" in
        rufh-check)
            {{ python }} -c "import json, urllib.request; rev = json.load(urllib.request.urlopen('https://datatracker.ietf.org/api/v1/doc/document/draft-ietf-httpbis-resumable-upload/'))['rev']; print(f'Latest IETF RUFH draft: {rev} (baseline: {{ baseline }})'); print(f'Diff: https://author-tools.ietf.org/diff?doc_1=draft-ietf-httpbis-resumable-upload-{{ baseline }}&doc_2=draft-ietf-httpbis-resumable-upload-{rev}') if rev != '{{ baseline }}' else print('Up to date.')"
            ;;
        *)
            echo "Unknown spec action '{{ action }}'. Expected: rufh-check." >&2
            exit 1
            ;;
    esac
