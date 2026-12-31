#!/usr/bin/env bash
# Builds the consumer app against a Maven repository, from an empty Gradle home, so nothing comes from a cache.
#
# usage: consume.sh <repository url> <group:artifact:version> <SHA256SUMS>
#   GRADLE  the Gradle command (default: gradle)
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "usage: $0 <repository url> <group:artifact:version> <SHA256SUMS>" >&2
    exit 2
fi
export APPROOV_MAVEN_URL="$1"
IFS=: read -r group artifact version <<< "$2"
APPROOV_SHA256="$(awk -v f="${group//.//}/$artifact/$version/$artifact-$version.aar" '$2 == f { print $1 }' "$3")"
export APPROOV_SHA256
if [[ -z "$APPROOV_SHA256" ]]; then
    echo "consume: no AAR of $2 in $3" >&2
    exit 1
fi
gradle="${GRADLE:-gradle}"
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export GRADLE_USER_HOME="$work/gradle-home"
cp -R "$here/consumer" "$work/app"
cd "$work/app"

echo "== release app with $2, signatures verified"
APPROOV_DEPENDENCY="$2" "$gradle" --no-daemon --console=plain -q :app:verifyResolvedPackage :app:assembleRelease

echo "== newest version from maven-metadata.xml"
report="$(APPROOV_DEPENDENCY="$group:$artifact:+" "$gradle" --no-daemon --console=plain -q :app:dependencies \
    --configuration releaseRuntimeClasspath)"
grep -F "$group:$artifact:+ -> $version" <<< "$report"

# the same app must fail on a repository without the package: proof that no cache or other repository supplies it
echo "== empty repository must fail"
if report="$(APPROOV_MAVEN_URL="${1%/}/empty" APPROOV_DEPENDENCY="$2" GRADLE_USER_HOME="$work/empty-home" \
    "$gradle" --no-daemon --console=plain -q :app:verifyResolvedPackage 2>&1)"; then
    echo "consume: the app got $2 from somewhere other than the repository under test" >&2
    exit 1
fi
grep -qF "Could not find $2" <<< "$report" || { echo "$report" >&2; exit 1; }
echo "consumed $2"
