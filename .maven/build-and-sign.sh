#!/usr/bin/env bash
# Makes the signed Maven bundle of io.approov:service.okhttp in .maven/bundle, in the Maven repository layout.
# Run "./gradlew assembleRelease -PapproovServiceVersion=<version>" first.
#
# usage: PGP_KEY_ID=... GPG_PASSWORD=... .maven/build-and-sign.sh <version>
set -euo pipefail

version="${1:-}"
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)\.[0-9]+)?$ ]]; then
    echo "usage: $0 <version>, such as 1.2.3 or 1.2.3-beta.1" >&2
    exit 2
fi
: "${PGP_KEY_ID:?is not set}" "${GPG_PASSWORD:?is not set}"

here="$(cd "$(dirname "$0")" && pwd)"
service="$here/../approov-service"
name="service.okhttp-$version"
target="$here/bundle/io/approov/service.okhttp/$version"
rm -rf "$here/bundle"
mkdir -p "$target"

cp "$service/build/outputs/aar/approov-service-release.aar" "$target/$name.aar"
cp "$service/docs/javadoc.jar" "$target/$name-javadoc.jar"
sed "s/VERSION_PLACEHOLDER/$version/g" "$service/pom.xml" > "$target/$name.pom"

for file in "$target/$name.aar" "$target/$name-javadoc.jar" "$target/$name.pom"; do
    # the passphrase goes through stdin, never the command line
    printf '%s' "$GPG_PASSWORD" | gpg --batch --yes --pinentry-mode loopback --passphrase-fd 0 \
        --local-user "$PGP_KEY_ID" --armor --detach-sign --output "$file.asc" "$file"
    md5sum "$file" | awk '{ print $1 }' > "$file.md5"
    for bits in 1 256 512; do
        shasum -a "$bits" "$file" | awk '{ print $1 }' > "$file.sha$bits"
    done
done
echo "signed bundle of $version in $here/bundle"
