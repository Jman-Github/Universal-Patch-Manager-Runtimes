import hashlib
import importlib.util
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile
import xml.etree.ElementTree as ET

spec = importlib.util.spec_from_file_location("release", Path(__file__).with_name("prepare-runtime-release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)

class ReleasePreparationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.signer = "a"*64
        self.configure("morphe", "app.universal.patch.manager.morphe.runtime", "morphe-plugin.apk")

    def configure(self, runtime, package, asset):
        module = release.MODULES[runtime]
        self.module = self.root/module
        manifest = ET.parse(release.ROOT/module/"src/main/AndroidManifest.xml")
        android = "{http://schemas.android.com/apk/res/android}"
        self.protocol = next(node.get(android + "value") for node in manifest.findall("application/meta-data")
                             if node.get(android + "name") == "app.universal.patch.manager.patcher.runtime.protocol")
        self.module.mkdir()
        (self.module/"src/main").mkdir(parents=True)
        (self.module/"src/main/AndroidManifest.xml").write_text("<manifest><application/></manifest>")
        self.item = dict(id=runtime, kind=runtime, packageName=package, assetName=asset)
        (self.root/"catalog.json").write_text(json.dumps(dict(plugins=[self.item])))
        (self.module/"version.properties").write_text("versionName=1.0.0\nversionCode=2\n")
        self.apk = self.module/"build/outputs/apk/release"/asset
        self.apk.parent.mkdir(parents=True)
        with zipfile.ZipFile(self.apk,"w") as apk:
            apk.writestr("classes.dex", b"fixture")
            apk.writestr("assets/jvm/upm-patcher-core.jar",b"fixture")
        self.package = self.item["packageName"]
        self.sdk_badge = "minSdkVersion:'26'"
        self.kind = runtime
        self.upstream_value = '"2.1.0" (Raw: "2.1.0")'
        self.metadata_owner = None
        self.feature_name = "app.universal.patch.manager.patcher.runtime"
        self.feature_owner = None
        self.feature_required = "false"

    def tearDown(self):
        self.temp.cleanup()

    def command(self, command, **kwargs):
        if "verify" in command:
            return "Signer #1 certificate SHA-256 digest: "+self.signer
        if "badging" in command:
            return f"package: name='{self.package}' versionCode='2' versionName='1.0.0'\n{self.sdk_badge}\n"
        xml = ["  E: manifest (line=2)"]
        if self.feature_name:
            indent = "      "
            if self.feature_owner:
                xml.append(indent + "E: " + self.feature_owner)
                indent += "    "
            xml.extend([indent + "E: uses-feature", indent + f'  A: android:name(0x01010003)="{self.feature_name}"'])
            if self.feature_required is not None:
                xml.append(indent + "  A: android:required(0x0101028e)=" + self.feature_required)
        xml.append("      E: application (line=8)")
        indent = "          "
        if self.metadata_owner:
            xml.append(indent + "E: " + self.metadata_owner + " (line=9)")
            indent += "    "
        for field, value in (("kind", f'"{self.kind}"'), ("protocol", self.protocol),
                             ("upstream", self.upstream_value), ("unrelated", '"other value"')):
            xml.append(indent + "E: meta-data (line=10)")
            xml.append(indent + f'  A: android:name(0x01010003)="app.universal.patch.manager.patcher.runtime.{field}"')
            if value is not None:
                xml.append(indent + "  A: android:value(0x01010024)=" + value)
        return "\n".join(xml)

    def prepare(self, tag=None):
        with patch.object(release,"ROOT",self.root), patch.object(release.subprocess,"check_output",side_effect=self.command), patch.dict(os.environ,{"RUNTIME_SIGNER_SHA256":"a"*64}):
            return release.prepare(self.item["id"],tag or self.item["id"] + "-v1.0.0",Path("tools"))

    def test_generates_metadata_from_the_verified_apk(self):
        destination = self.prepare()
        metadata = json.loads((destination/"runtime-release.json").read_text())
        self.assertEqual(metadata["sha256"],hashlib.sha256(self.apk.read_bytes()).hexdigest())
        self.assertEqual(metadata["size"],self.apk.stat().st_size)
        self.assertEqual(metadata["upstreamVersion"],"2.1.0")
        self.assertEqual(metadata["versionCode"],2)

    def test_uses_minimum_sdk_from_apk_not_target_or_a_constant(self):
        for label in ("minSdkVersion", "sdkVersion"):
            with self.subTest(label=label):
                self.sdk_badge = f"{label}:'31'\ntargetSdkVersion:'36'"
                manifest = json.loads((self.prepare()/"runtime-release.json").read_text())
                self.assertEqual(manifest["minSdk"], 31)

    def test_requires_a_numeric_apk_minimum_sdk(self):
        self.sdk_badge = "targetSdkVersion:'36'"
        with self.assertRaisesRegex(ValueError, "minimum SDK"):
            self.prepare()

    def test_rejects_apk_kind_the_manager_would_reject(self):
        self.kind = "reseam"
        with self.assertRaisesRegex(ValueError, "kind"):
            self.prepare()

    def test_upstream_must_be_a_string_on_its_own_metadata_element(self):
        for value in (None, "42"):
            with self.subTest(value=value):
                self.upstream_value = value
                with self.assertRaisesRegex(ValueError, "upstream"):
                    self.prepare()

    def test_requires_the_optional_top_level_runtime_discovery_feature(self):
        marker = self.feature_name
        for name, owner, required in ((None, None, None), (marker + ".other", None, "false"),
                                      (marker, "feature-group", "false"), (marker, None, "true"),
                                      (marker, None, None)):
            with self.subTest(name=name, owner=owner, required=required):
                self.feature_name, self.feature_owner, self.feature_required = name, owner, required
                with self.assertRaisesRegex(ValueError, "feature"):
                    self.prepare()

    def test_stale_files_cannot_join_the_verified_release(self):
        destination = self.prepare()
        leftover = destination / "previous-runtime.apk"
        leftover.write_bytes(b"not verified in this run")
        with self.assertRaisesRegex(ValueError, "previous-runtime.apk"):
            self.prepare()
        self.assertEqual(leftover.read_bytes(), b"not verified in this run")

    def test_component_metadata_is_not_application_metadata(self):
        self.metadata_owner = "provider"
        with self.assertRaises(ValueError):
            self.prepare()

    def test_rejects_missing_dex_and_empty_engine_host(self):
        for dex, host in ((None, b"host"), (b"dex", b"")):
            with self.subTest(dex=dex, host=host):
                with zipfile.ZipFile(self.apk, "w") as apk:
                    if dex is not None:
                        apk.writestr("classes.dex", dex)
                    apk.writestr("assets/jvm/upm-patcher-core.jar", host)
                with self.assertRaises(ValueError):
                    self.prepare()
                self.assertFalse((self.root/"runtime-release-assets").exists())

    def test_reseam_requires_real_nonempty_native_abi_entries(self):
        self.configure("reseam", "app.universal.patch.manager.reseam.runtime", "reseam-runtime.apk")
        for path, data in (("lib/x86_64/unused/libreseam-sdk-native.so", b"lib"),
                           ("lib/x86_64/libreseam-sdk-native.so", b"")):
            with self.subTest(path=path):
                with zipfile.ZipFile(self.apk, "w") as apk:
                    apk.writestr("classes.dex", b"dex")
                    apk.writestr(path, data)
                with self.assertRaises(ValueError):
                    self.prepare()
                self.assertFalse((self.root/"runtime-release-assets").exists())

    def test_v21_requires_the_legacy_host_inside_its_archive(self):
        self.configure("revanced-v21", "app.universal.patch.manager.revanced.v21.runtime", "revanced.v21-plugin.apk")
        from io import BytesIO
        for host, dex in ((None, b"dex"), (b"", b"dex"), (b"host", None), (b"host", b""), (b"host", b"dex")):
            with self.subTest(host=host, dex=dex):
                nested = BytesIO()
                with zipfile.ZipFile(nested, "w") as jar:
                    if host is not None:
                        jar.writestr("assets/jvm/revanced-legacy-patcher-core.jar", host)
                    if dex is not None:
                        jar.writestr("classes.dex", dex)
                with zipfile.ZipFile(self.apk, "w") as apk:
                    apk.writestr("classes.dex", b"dex")
                    apk.writestr("assets/jvm/revanced21-patcher-core.jar", b"host")
                    apk.writestr("assets/runtimes/revanced-legacy-runtime.jar", nested.getvalue())
                if host and dex:
                    self.assertTrue((self.prepare()/"runtime-release.json").is_file())
                else:
                    with self.assertRaises(ValueError):
                        self.prepare()
                    self.assertFalse((self.root/"runtime-release-assets").exists())

    def test_engine_keeps_its_existing_host_protocol(self):
        metadata = json.loads((self.prepare()/"runtime-release.json").read_text())
        self.assertEqual((metadata["minHostProtocol"], metadata["maxHostProtocol"]), (1, 1))

    def test_new_shared_jvm_is_not_advertised_to_older_launchers(self):
        self.configure("shared-support", "app.universal.patch.manager.support.runtime", "shared-support-plugin.apk")
        with zipfile.ZipFile(self.apk, "w") as apk:
            apk.writestr("assets/jvm/tools-patcher-core.jar", b"tools")
            apk.writestr("assets/jvm/modules.xz", b"modules")
            for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
                apk.writestr(f"assets/jvm/bionic-jdk-25.0.5.1-3/{abi}.zip.xz", b"image")
                if abi != "arm64-v8a":
                    apk.writestr(f"assets/jvm/{abi}.modules.delta.xz", b"delta")
        self.upstream_value = '"OpenJDK 25.0.5.1-3" (Raw: "OpenJDK 25.0.5.1-3")'
        metadata = json.loads((self.prepare()/"runtime-release.json").read_text())
        self.assertEqual(metadata["upstreamVersion"], "OpenJDK 25.0.5.1-3")
        self.assertEqual(self.protocol, "3")
        self.assertEqual((metadata["minHostProtocol"], metadata["maxHostProtocol"]), (3, 3))
        # A stale APK built with the new images but an older launcher protocol must never be published.
        for old_protocol in ("1", "2"):
            self.protocol = old_protocol
            with self.assertRaisesRegex(ValueError, "Shared Support protocol 3"):
                self.prepare()

    def test_nonbase_module_delta_must_be_present_and_nonempty(self):
        self.configure("shared-support", "app.universal.patch.manager.support.runtime", "shared-support-plugin.apk")
        for target in ("armeabi-v7a", "x86_64"):
            for data in (None, b""):
                with self.subTest(target=target, data=data):
                    with zipfile.ZipFile(self.apk, "w") as apk:
                        apk.writestr("assets/jvm/tools-patcher-core.jar", b"tools")
                        apk.writestr("assets/jvm/modules.xz", b"modules")
                        for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
                            apk.writestr(f"assets/jvm/bionic-jdk-25.0.5.1-3/{abi}.zip.xz", b"image")
                            if abi != "arm64-v8a" and (abi != target or data is not None):
                                apk.writestr(f"assets/jvm/{abi}.modules.delta.xz", data if abi == target else b"delta")
                    with self.assertRaisesRegex(ValueError, target):
                        self.prepare()
                    self.assertFalse((self.root/"runtime-release-assets").exists())

    def test_refuses_empty_shared_jvm_image_before_publishing_metadata(self):
        self.configure("shared-support", "app.universal.patch.manager.support.runtime", "shared-support-plugin.apk")
        with zipfile.ZipFile(self.apk, "w") as apk:
            apk.writestr("assets/jvm/tools-patcher-core.jar", b"tools")
            apk.writestr("assets/jvm/modules.xz", b"modules")
            for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
                apk.writestr(f"assets/jvm/bionic-jdk-25.0.5.1-3/{abi}.zip.xz", b"" if abi == "arm64-v8a" else b"image")
        with self.assertRaisesRegex(ValueError, "support payload"):
            self.prepare()
        self.assertFalse((self.root/"runtime-release-assets").exists())

    def test_publishes_the_app_icon_preview(self):
        main = self.module/"src/main"
        (main/"res/drawable").mkdir(parents=True)
        (main/"AndroidManifest.xml").write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:icon="@drawable/app_icon"/></manifest>')
        (main/"res/drawable/app_icon.xml").write_text('<vector xmlns:android="http://schemas.android.com/apk/res/android" android:viewportWidth="24" android:viewportHeight="24"><path android:pathData="M0,0L24,24" android:fillColor="#FF112233"/></vector>')
        destination = self.prepare()
        self.assertIn("M0,0L24,24", (destination/"runtime-icon.svg").read_text())

    def test_rejects_a_different_signing_key(self):
        self.signer="b"*64
        with self.assertRaises(ValueError): self.prepare()

    def test_rejects_wrong_package(self):
        self.package="other.package"
        with self.assertRaises(ValueError): self.prepare()

    def test_rejects_tag_version_mismatch(self):
        with self.assertRaises(ValueError): self.prepare("morphe-v2.0.0")

    def test_rejects_missing_jvm_host(self):
        with zipfile.ZipFile(self.apk,"w") as apk: apk.writestr("classes.dex",b"fixture")
        with self.assertRaises(ValueError): self.prepare()

if __name__=="__main__": unittest.main()
