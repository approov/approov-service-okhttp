#!/usr/bin/env python3
"""Checks, uploads and verifies a signed Maven bundle on a Maven repository stored in an S3 bucket.

  check    <dir>                         check the files on disk and write SHA256SUMS
  upload   <dir> --root R                upload the files, then add the version to maven-metadata.xml
  verify   <SHA256SUMS> --url U --root R  download every file without credentials and check it
  remove   <SHA256SUMS> --root R          delete a test copy

<dir> holds the Maven layout (io/approov/<artifact>/<version>/<file>). R is a test folder, such as
test/123-1/, or "production" for the top level of the repository.

upload and remove read MAVEN_PRODUCTION_S3_ENDPOINT, MAVEN_PRODUCTION_S3_BUCKET, MAVEN_PRODUCTION_ACCESS_KEY_ID and
MAVEN_PRODUCTION_SECRET_ACCESS_KEY. Released files are permanent, so every write outside test/ is refused unless
MAVEN_PRODUCTION_PUBLISH=enabled.
"""
import argparse, datetime, hashlib, hmac, os, re, subprocess, sys, tempfile, time
import urllib.error, urllib.parse, urllib.request, xml.etree.ElementTree as ET
from pathlib import Path

PRIMARY_KEY = "C771F0E002E89F5BAB8AB977BD92D991C53ACA91"
KEY_SERVERS = ("https://keyserver.ubuntu.com", "https://keys.openpgp.org")
HASHES = ("md5", "sha1", "sha256", "sha512")
VERSION = re.compile(r"\d+\.\d+\.\d+(-(?:alpha|beta|rc)\.\d+)?")
ROOT = re.compile(r"test/[a-z0-9][a-z0-9-]*/")
MAIN = {"aar": ".aar", "jar": ".jar", "pom": None}
SIDE = tuple("." + h for h in HASHES) + (".asc",)


class Failure(Exception):
    pass


def need(ok, message):
    if not ok:
        raise Failure(message)


def digest(data, name="sha256"):
    return hashlib.new(name, data).hexdigest()


# ---------------------------------------------------------------- bundle

def check_pom(data, artifact, version):
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    root = ET.fromstring(data)
    text = lambda path: (root.findtext("/".join("m:" + p for p in path.split("/")), "", ns) or "").strip()
    need(b"PLACEHOLDER" not in data, "POM still has a placeholder")
    for path in ("groupId", "artifactId", "version", "name", "description", "url", "licenses/license/name",
                 "licenses/license/url", "developers/developer/name", "scm/connection",
                 "scm/developerConnection", "scm/url"):
        need(text(path), f"POM has no {path}")
    need(text("artifactId") == artifact, f"POM artifactId is {text('artifactId')}, expected {artifact}")
    need(text("version") == version, f"POM version is {text('version')}, expected {version}")
    return text("groupId"), text("packaging") or "jar"


def check_signature(data, signature, home, name):
    with tempfile.TemporaryDirectory() as tmp:
        body, asc = Path(tmp, "body"), Path(tmp, "body.asc")
        body.write_bytes(data)
        asc.write_bytes(signature)
        result = subprocess.run(["gpg", "--homedir", home, "--batch", "--status-fd", "1", "--verify",
                                 str(asc), str(body)], capture_output=True, text=True)
    status = [line.split()[1:] for line in result.stdout.splitlines() if line.startswith("[GNUPG:]")]
    valid = [s for s in status if s[0] == "VALIDSIG"]
    # the last field of VALIDSIG is the primary key, also when a subkey made the signature
    need(result.returncode == 0 and len(valid) == 1 and valid[0][-1] == PRIMARY_KEY,
         f"{name}: no good signature from {PRIMARY_KEY}")


def import_key(home):
    """Gets the public key as a customer does, from a key server into an empty keyring."""
    os.chmod(home, 0o700)
    for _ in range(3):
        for server in KEY_SERVERS:
            try:
                key = http("GET", f"{server}/pks/lookup?op=get&options=mr&search=0x{PRIMARY_KEY}")[2]
            except (Failure, OSError):
                continue
            subprocess.run(["gpg", "--homedir", home, "--batch", "--import"], input=key, capture_output=True)
            listed = subprocess.run(["gpg", "--homedir", home, "--batch", "--with-colons", "--list-keys"],
                                    capture_output=True, text=True).stdout
            if PRIMARY_KEY in listed:
                return
        time.sleep(3)
    raise Failure("the public signing key is not available from a key server")


def check_files(files, home):
    """files maps a Maven path to its bytes. Returns the (group, artifact, version) of each component."""
    components = {}
    for path in files:
        parts = path.split("/")
        need(len(parts) >= 5 and parts[:2] == ["io", "approov"], f"{path}: not in the io/approov layout")
        components.setdefault("/".join(parts[:-1]), []).append(parts[-1])
    need(components, "the bundle is empty")
    found = []
    for folder, names in sorted(components.items()):
        group, artifact, version = folder.split("/")[:-2], *folder.split("/")[-2:]
        need(VERSION.fullmatch(version), f"{folder}: {version} is not a release version")
        prefix = f"{artifact}-{version}"
        primary = sorted(n for n in names if not n.endswith(SIDE))
        need(f"{prefix}.pom" in primary, f"{folder}: no POM")
        pom_group, packaging = check_pom(files[f"{folder}/{prefix}.pom"], artifact, version)
        need(pom_group == ".".join(group), f"{folder}: POM groupId is {pom_group}")
        need(packaging in MAIN, f"{folder}: packaging {packaging} is not known")
        allowed = {f"{prefix}.pom", f"{prefix}.module", f"{prefix}-sources.jar", f"{prefix}-javadoc.jar"}
        if MAIN[packaging]:
            allowed.add(prefix + MAIN[packaging])
            for name in (prefix + MAIN[packaging], f"{prefix}-javadoc.jar"):
                need(name in primary, f"{folder}: {name} is missing")
        need(set(primary) <= allowed, f"{folder}: unexpected files {sorted(set(primary) - allowed)}")
        expected = {n + s for n in primary for s in ("",) + SIDE}
        need(set(names) == expected, f"{folder}: missing or unexpected files {sorted(set(names) ^ expected)}")
        for name in primary:
            data = files[f"{folder}/{name}"]
            need(data, f"{name} is empty")
            for h in HASHES:
                need(files[f"{folder}/{name}.{h}"].decode().strip() == digest(data, h), f"{name}.{h} is wrong")
            check_signature(data, files[f"{folder}/{name}.asc"], home, name)
        found.append((".".join(group), artifact, version))
    return found


def read_bundle(directory):
    base = Path(directory)
    return {p.relative_to(base).as_posix(): p.read_bytes() for p in sorted(base.rglob("*")) if p.is_file()}


# ---------------------------------------------------------------- HTTP and S3

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


OPENER = urllib.request.build_opener(NoRedirect)


def http(method, url, body=None, headers=None, accept=(200,)):
    headers = {"User-Agent": "approov-maven-release", **(headers or {})}
    for attempt in range(4):
        try:
            with OPENER.open(urllib.request.Request(url, body, headers, method=method), timeout=60) as r:
                status, head, data = r.status, r.headers, r.read()
        except urllib.error.HTTPError as e:
            status, head, data = e.code, e.headers, e.read()
        except OSError:
            if attempt == 3:
                raise
            time.sleep(2 ** attempt)
            continue
        if status >= 500 and attempt < 3:
            time.sleep(2 ** attempt)
            continue
        break
    need(status in accept, f"{method} {urllib.parse.urlsplit(url).path}: HTTP {status}")
    return status, head, data


def publishing_enabled():
    return os.environ.get("MAVEN_PRODUCTION_PUBLISH") == "enabled"


class Bucket:
    def __init__(self):
        env = {k: os.environ.get("MAVEN_PRODUCTION_" + k, "").strip()
               for k in ("S3_ENDPOINT", "S3_BUCKET", "ACCESS_KEY_ID", "SECRET_ACCESS_KEY")}
        for name, value in env.items():
            need(value, f"MAVEN_PRODUCTION_{name} is not set")
        self.host = urllib.parse.urlsplit(env["S3_ENDPOINT"]).netloc
        need(self.host, "MAVEN_PRODUCTION_S3_ENDPOINT is not a URL")
        self.bucket, self.key, self.secret = env["S3_BUCKET"], env["ACCESS_KEY_ID"], env["SECRET_ACCESS_KEY"]

    def call(self, method, key, body=b"", extra=None, accept=(200,)):
        # the last line of defence: whatever the caller does, only a release writes outside the test folders
        need(method == "GET" or key.startswith(("test/", "meta/test/")) or publishing_enabled(),
             f"refused to {method} {key}: publishing to production is off")
        path = "/" + urllib.parse.quote(f"{self.bucket}/{key}")
        now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        headers = {"host": self.host, "x-amz-content-sha256": digest(body), "x-amz-date": now}
        headers.update({k.lower(): v for k, v in (extra or {}).items()})
        names = ";".join(sorted(headers))
        canonical = "\n".join([method, path, "", *(f"{k}:{headers[k]}" for k in sorted(headers)), "", names,
                               digest(body)])
        scope = f"{now[:8]}/auto/s3/aws4_request"
        signing = ("AWS4" + self.secret).encode()
        for part in scope.split("/"):
            signing = hmac.new(signing, part.encode(), hashlib.sha256).digest()
        signature = hmac.new(signing, f"AWS4-HMAC-SHA256\n{now}\n{scope}\n{digest(canonical.encode())}".encode(),
                             hashlib.sha256).hexdigest()
        headers["Authorization"] = (f"AWS4-HMAC-SHA256 Credential={self.key}/{scope}, "
                                    f"SignedHeaders={names}, Signature={signature}")
        return http(method, f"https://{self.host}{path}", body if method == "PUT" else None, headers, accept)

    def create(self, key, data):
        """Creates an object and never replaces one. An identical object is left from an interrupted upload."""
        kind = "application/java-archive" if key.endswith((".jar", ".aar")) else \
            "text/xml" if key.endswith((".pom", ".xml")) else "text/plain"
        # look first: the server closes the connection on a large PUT that it refuses
        status, _, current = self.call("GET", key, accept=(200, 404))
        if status == 404:
            # 412 when the object appeared in between, 409 when a bucket lock protects it
            status, _, _ = self.call("PUT", key, data, {"If-None-Match": "*", "Content-Type": kind}, (200, 409, 412))
            if status == 200:
                return
            current = self.call("GET", key)[2]
        need(current == data, f"{key} already exists with different content")
        print(f"  already there, identical: {key}")


# ---------------------------------------------------------------- metadata

def version_key(version):
    numbers, _, qualifier = version.partition("-")
    word, _, number = qualifier.partition(".")
    return [int(n) for n in numbers.split(".")], not qualifier, word, int(number or 0)


def add_version(current, group, artifact, version):
    versions = {version}
    if current:
        root = ET.fromstring(current)
        need((root.findtext("groupId"), root.findtext("artifactId")) == (group, artifact),
             "the current maven-metadata.xml is for another package")
        versions |= {v.text.strip() for v in root.findall("versioning/versions/version")}
    ordered = sorted(versions, key=version_key)
    stable = [v for v in ordered if "-" not in v] or ordered
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d%H%M%S")
    lines = ['<?xml version="1.0" encoding="UTF-8"?>', "<metadata>", f"  <groupId>{group}</groupId>",
             f"  <artifactId>{artifact}</artifactId>", "  <versioning>", f"    <latest>{ordered[-1]}</latest>",
             f"    <release>{stable[-1]}</release>", "    <versions>",
             *(f"      <version>{v}</version>" for v in ordered), "    </versions>",
             f"    <lastUpdated>{stamp}</lastUpdated>", "  </versioning>", "</metadata>", ""]
    return "\n".join(lines).encode()


def update_metadata(bucket, root, group, artifact, version):
    # metadata changes with each release, so it is kept outside io/, whose files are permanent
    key = f"meta/{root}{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    status, head, current = bucket.call("GET", key, accept=(200, 404))
    current = current if status == 200 else None
    data = add_version(current, group, artifact, version)
    guard = {"If-Match": head["ETag"]} if current else {"If-None-Match": "*"}
    status, _, _ = bucket.call("PUT", key, data, {**guard, "Content-Type": "text/xml"}, (200, 412))
    need(status == 200, "maven-metadata.xml changed during the upload; run the upload again")
    for h in HASHES:
        bucket.call("PUT", f"{key}.{h}", digest(data, h).encode(), {"Content-Type": "text/plain"})
    print(f"  {group}:{artifact} metadata now lists {version}")


# ---------------------------------------------------------------- commands

def root_of(value):
    if value == "production":
        return ""
    need(ROOT.fullmatch(value), f"root {value!r} is not valid")
    return value


def command_check(args):
    files = read_bundle(args.directory)
    with tempfile.TemporaryDirectory() as home:
        import_key(home)
        for component in check_files(files, home):
            print("checked " + ":".join(component))
    Path(args.manifest).write_text("".join(f"{digest(d)}  {p}\n" for p, d in sorted(files.items())))


def read_manifest(path):
    rows = [line.split("  ", 1) for line in Path(path).read_text().splitlines() if line]
    need(rows, "SHA256SUMS is empty")
    return {name: value for value, name in rows}


def command_upload(args):
    root = root_of(args.root)
    if not root:
        need(publishing_enabled(), "publishing to production is off (MAVEN_PRODUCTION_PUBLISH is not enabled)")
    files, manifest = read_bundle(args.directory), read_manifest(args.manifest)
    need({p: digest(d) for p, d in files.items()} == manifest, "the bundle is not the one that was checked")
    with tempfile.TemporaryDirectory() as home:
        import_key(home)
        components = check_files(files, home)
    bucket = Bucket()
    for path in sorted(files):
        bucket.create(root + path, files[path])
    print(f"uploaded {len(files)} files")
    for component in components:
        update_metadata(bucket, root, *component)


def command_verify(args):
    base = args.url.rstrip("/") + "/" + root_of(args.root)
    need(base.startswith("https://"), "the repository URL is not https")
    manifest, files = read_manifest(args.manifest), {}
    for path, expected in sorted(manifest.items()):
        _, head, data = http("GET", base + path, headers={"Cache-Control": "no-cache"})
        need(digest(data) == expected, f"{path}: the repository serves different content")
        if args.fresh:
            need(head.get("CF-Cache-Status", "MISS") != "HIT", f"{path}: served from a cache")
        files[path] = data
    with tempfile.TemporaryDirectory() as home:
        import_key(home)
        components = check_files(files, home)
    for group, artifact, version in components:
        path = f"{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
        data = http("GET", base + path)[2]
        listed = [v.text for v in ET.fromstring(data).findall("versioning/versions/version")]
        need(version in listed, f"maven-metadata.xml does not list {version}")
        for h in HASHES:
            need(http("GET", f"{base}{path}.{h}")[2].decode().strip() == digest(data, h),
                 f"maven-metadata.xml.{h} is wrong")
        absent = f"{group.replace('.', '/')}/{artifact}/0.0.0/{artifact}-0.0.0.pom"
        http("GET", base + absent, accept=(404,))
        print(f"verified {group}:{artifact}:{version} ({len(files)} files)")


def command_remove(args):
    root = root_of(args.root)
    need(root, "only a test copy can be removed")
    paths = list(read_manifest(args.manifest))
    metadata = {f"meta/{root}{p.rsplit('/', 2)[0]}/maven-metadata.xml" for p in paths}
    bucket = Bucket()
    for key in [root + p for p in paths] + [m + s for m in sorted(metadata) for s in ("", *("." + h for h in HASHES))]:
        bucket.call("DELETE", key, accept=(204, 404))
    print(f"removed {root}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True)
    for name, run in (("check", command_check), ("upload", command_upload), ("verify", command_verify),
                      ("remove", command_remove)):
        sub = commands.add_parser(name)
        sub.set_defaults(run=run)
        if name in ("verify", "remove"):
            sub.add_argument("manifest")
        if name == "verify":
            sub.add_argument("--url", required=True)
            sub.add_argument("--fresh", action="store_true", help="fail when a file comes from the CDN cache")
        if name in ("check", "upload"):
            sub.add_argument("directory")
            sub.add_argument("--manifest", default="SHA256SUMS")
        if name != "check":
            sub.add_argument("--root", required=True)
    args = parser.parse_args()
    try:
        args.run(args)
    except (Failure, ET.ParseError, OSError) as error:
        sys.exit(f"error: {error}")


if __name__ == "__main__":
    main()
