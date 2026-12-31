#!/usr/bin/env python3
"""Proves that maven_repo.py refuses bad bundles. usage: test_maven_repo.py <a good signed bundle>"""
import os, subprocess, sys, tempfile, unittest
from unittest import mock
from pathlib import Path

import maven_repo as repo

GOOD = {}
HOME = None


def rehash(files, path):
    for h in repo.HASHES:
        files[f"{path}.{h}"] = repo.digest(files[path], h).encode()


class Bundle(unittest.TestCase):
    def setUp(self):
        self.files = dict(GOOD)
        self.pom = next(p for p in self.files if p.endswith(".pom"))
        self.main = next(p for p in self.files if p.endswith((".aar", ".jar")) and "-javadoc" not in p)

    def refused(self, message):
        with self.assertRaisesRegex(repo.Failure, message):
            repo.check_files(self.files, HOME)

    def test_good(self):
        self.assertTrue(repo.check_files(self.files, HOME))

    def test_changed_byte(self):
        data = self.files[self.main]
        self.files[self.main] = data[:-1] + bytes([data[-1] ^ 1])
        self.refused("is wrong")

    def test_changed_byte_with_new_checksums(self):
        self.files[self.main] += b"x"
        rehash(self.files, self.main)
        self.refused("no good signature")

    def test_wrong_checksum(self):
        for h in repo.HASHES:
            files = self.files = dict(GOOD)
            files[f"{self.main}.{h}"] = b"00"
            self.refused(f"{h} is wrong")

    def test_no_signature(self):
        del self.files[self.main + ".asc"]
        self.refused("missing or unexpected files")

    def test_signature_of_another_file(self):
        self.files[self.main + ".asc"] = self.files[self.pom + ".asc"]
        self.refused("no good signature")

    def test_signature_from_another_key(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = Path(tmp, "body")
            body.write_bytes(self.files[self.main])
            gpg = ["gpg", "--homedir", HOME, "--batch", "--pinentry-mode", "loopback", "--passphrase", ""]
            other = "Another Key <other@example.com>"
            subprocess.run([*gpg, "--quick-gen-key", other, "ed25519", "sign", "1d"], check=True, capture_output=True)
            subprocess.run([*gpg, "--local-user", other, "--detach-sign", str(body)], check=True, capture_output=True)
            self.files[self.main + ".asc"] = Path(tmp, "body.sig").read_bytes()
        self.refused("no good signature")

    def edit_pom(self, old, new):
        self.assertIn(old, self.files[self.pom])
        self.files[self.pom] = self.files[self.pom].replace(old, new)
        rehash(self.files, self.pom)

    def test_pom_without_license(self):
        self.edit_pom(b"license>", b"other>")
        self.refused("POM has no licenses/license/name")

    def test_pom_of_another_version(self):
        self.edit_pom(b"<version>", b"<version>9")
        self.refused("POM version is 9")

    def test_pom_placeholder(self):
        self.edit_pom(b"<name>", b"<name>VERSION_PLACEHOLDER")
        self.refused("placeholder")

    def test_missing_files(self):
        for path in (self.main, self.pom, self.main.rsplit(".", 1)[0] + "-javadoc.jar"):
            self.files = {p: d for p, d in GOOD.items() if not p.startswith(path)}
            self.refused("missing|no POM")

    def test_wrong_file_name(self):
        for path in [p for p in self.files if p.startswith(self.main)]:
            self.files[path.replace(".aar", "-debug.aar").replace(".jar", "-debug.jar")] = self.files.pop(path)
        self.refused("missing|unexpected")

    def test_metadata_in_bundle(self):
        self.files[self.pom.rsplit("/", 1)[0] + "/maven-metadata.xml"] = b"<metadata/>"
        self.refused("unexpected files")

    def test_snapshot(self):
        self.files = {p.replace("/" + p.split("/")[-2] + "/", "/9.9.9-SNAPSHOT/"): d for p, d in self.files.items()}
        self.refused("not a release version")


class Metadata(unittest.TestCase):
    def versions(self, *added):
        data = None
        for version in added:
            data = repo.add_version(data, "io.approov", "x", version)
        root = repo.ET.fromstring(data)
        return ([v.text for v in root.findall("versioning/versions/version")], root.findtext("versioning/latest"),
                root.findtext("versioning/release"))

    def test_order(self):
        self.assertEqual(self.versions("2.0.10", "2.0.0", "2.0.9", "2.0.9"),
                         (["2.0.0", "2.0.9", "2.0.10"], "2.0.10", "2.0.10"))

    def test_beta(self):
        self.assertEqual(self.versions("2.1.0-beta.1", "2.0.0"),
                         (["2.0.0", "2.1.0-beta.1"], "2.1.0-beta.1", "2.0.0"))
        self.assertEqual(self.versions("2.1.0", "2.1.0-beta.2", "2.1.0-beta.10")[0],
                         ["2.1.0-beta.2", "2.1.0-beta.10", "2.1.0"])


class Root(unittest.TestCase):
    def test_roots(self):
        self.assertEqual(repo.root_of("test/12-1/"), "test/12-1/")
        self.assertEqual(repo.root_of("production"), "")
        for root in ("", "/", "test", "test/", "../", "io/", "io/approov/", "meta/x/", "runs/1/", "test/../"):
            with self.assertRaises(repo.Failure):
                repo.root_of(root)

    def test_writes_outside_test_are_refused(self):
        env = {"MAVEN_PRODUCTION_S3_ENDPOINT": "https://127.0.0.1:1", "MAVEN_PRODUCTION_S3_BUCKET": "b",
               "MAVEN_PRODUCTION_ACCESS_KEY_ID": "k", "MAVEN_PRODUCTION_SECRET_ACCESS_KEY": "s"}
        with mock.patch.dict(os.environ, env, clear=True), mock.patch.object(repo, "http") as http:
            bucket = repo.Bucket()
            for key in ("io/approov/x", "meta/io/approov/x", "x", "testing/x"):
                for method in ("PUT", "DELETE"):
                    with self.assertRaisesRegex(repo.Failure, "publishing to production is off"):
                        bucket.call(method, key)
            http.assert_not_called()
            bucket.call("PUT", "test/1/x")
            http.assert_called_once()


if __name__ == "__main__":
    GOOD.update(repo.read_bundle(sys.argv.pop(1)))
    with tempfile.TemporaryDirectory() as HOME:
        repo.import_key(HOME)
        unittest.main(verbosity=2)
