#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    echo "Usage: $0 <X.Y.Z> <output-notes-file>" >&2
    exit 2
fi

version=$1
output=$2
if [[ ! $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Invalid version '$version': expected X.Y.Z" >&2
    exit 2
fi

attempts=${RELEASE_CHECK_ATTEMPTS:-10}
retry_seconds=${RELEASE_CHECK_RETRY_SECONDS:-15}
if [[ ! $attempts =~ ^[1-9][0-9]*$ ]] || [[ ! $retry_seconds =~ ^[0-9]+$ ]]; then
    echo "RELEASE_CHECK_ATTEMPTS must be positive and RELEASE_CHECK_RETRY_SECONDS non-negative" >&2
    exit 2
fi

project_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
tag="v$version"
if ! git -C "$project_root" rev-parse --verify --quiet "refs/tags/$tag^{commit}" >/dev/null; then
    echo "Required tag $tag does not exist" >&2
    exit 1
fi

temporary=$(mktemp -d)
trap 'rm -rf "$temporary"' EXIT
section="$temporary/changelog.md"
if ! awk -v version="$version" '
    index($0, "## [" version "] - ") == 1 { found = 1; next }
    found && /^## \[/ { exit }
    found { print }
    END { if (!found) exit 42 }
' "$project_root/CHANGELOG.md" >"$section"; then
    echo "CHANGELOG.md has no section for $version" >&2
    exit 1
fi
if ! grep -q '[^[:space:]]' "$section"; then
    echo "CHANGELOG.md section for $version is empty" >&2
    exit 1
fi

maven_base=${PLAYWRIGHT_UI_MAVEN_BASE:-https://repo.maven.apache.org/maven2}
portal_url=${PLAYWRIGHT_UI_PORTAL_URL:-https://plugins.gradle.org/plugin/io.github.pavellavrinovich.playwright-ui}

wait_for_artifact() {
    local name=$1
    local url=$2
    local attempt
    for ((attempt = 1; attempt <= attempts; attempt++)); do
        if curl --fail --silent --show-error --location --head --max-time 20 \
            --output /dev/null "$url"; then
            echo "Verified $name"
            return 0
        fi
        if ((attempt < attempts)); then sleep "$retry_seconds"; fi
    done
    echo "$name is not available at $url after $attempts attempts" >&2
    return 1
}

artifact_path="io/github/pavellavrinovich"
wait_for_artifact "playwright-ui-lib $version" \
    "$maven_base/$artifact_path/playwright-ui-lib/$version/playwright-ui-lib-$version.pom"
wait_for_artifact "playwright-ui-maven-plugin $version" \
    "$maven_base/$artifact_path/playwright-ui-maven-plugin/$version/playwright-ui-maven-plugin-$version.pom"

portal_html="$temporary/plugin-portal.html"
portal_version=""
for ((attempt = 1; attempt <= attempts; attempt++)); do
    if curl --fail --silent --show-error --location --max-time 20 \
        --output "$portal_html" "$portal_url"; then
        portal_version=$(sed -n \
            's:.*<p id="plugin-id-version"[^>]*>\([^<]*\)</p>.*:\1:p' \
            "$portal_html" | head -n 1)
        if [[ $portal_version == "$version" ]]; then
            echo "Verified Gradle Plugin Portal version $version"
            break
        fi
        echo "Plugin Portal shows version '${portal_version:-unknown}', waiting for $version" >&2
    fi
    if ((attempt < attempts)); then sleep "$retry_seconds"; fi
done
if [[ $portal_version != "$version" ]]; then
    echo "Gradle Plugin Portal version $version is not available at $portal_url after $attempts attempts" >&2
    exit 1
fi

mkdir -p "$(dirname "$output")"
{
    printf '## Distribution\n\n'
    printf -- '- [Maven Central: playwright-ui-lib](https://central.sonatype.com/artifact/io.github.pavellavrinovich/playwright-ui-lib/%s)\n' "$version"
    printf -- '- [Maven Central: playwright-ui-maven-plugin](https://central.sonatype.com/artifact/io.github.pavellavrinovich/playwright-ui-maven-plugin/%s)\n' "$version"
    printf -- '- [Gradle Plugin Portal](https://plugins.gradle.org/plugin/io.github.pavellavrinovich.playwright-ui)\n\n'
    printf '## Changes\n\n'
    cat "$section"
} >"$output"

echo "Prepared release notes for $tag at $output"
