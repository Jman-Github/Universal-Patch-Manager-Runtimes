#!/usr/bin/env python3
"""Prepare one verified runtime release; never publish from this script."""
import argparse, hashlib, json, os, re, shutil, subprocess, zipfile
from pathlib import Path
from runtime_app_icon import export_app_icon
ROOT = Path(__file__).resolve().parents[2]
MODULES = {"revanced-v21":"revanced.v21-runtime-plugin", "revanced-v22":"revanced.v22-runtime-plugin", "morphe":"morphe-runtime", "reseam":"reseam-runtime", "shared-support":"shared-support"}

def inspect_runtime_payload(runtime_id, host_protocol, apk):
    """Only advertise execution modes and ABIs the manager can actually load."""
    def nonempty(archive, path):
        try:
            return archive.getinfo(path).file_size > 0
        except KeyError:
            return False

    with zipfile.ZipFile(apk) as archive:
        if runtime_id == "shared-support":
            if host_protocol != 2:
                raise ValueError("The bundled JVM requires Shared Support protocol 2")
            required = ["assets/jvm/modules.xz", "assets/jvm/tools-patcher-core.jar"]
            required += [f"assets/jvm/bionic-jdk-25.0.5.1-2/{abi}.zip.xz"
                         for abi in ("arm64-v8a", "armeabi-v7a", "x86_64")]
            required += [f"assets/jvm/{abi}.modules.delta.xz" for abi in ("armeabi-v7a", "x86_64")]
            missing = [path for path in required if not nonempty(archive, path)]
            if missing:
                raise ValueError("Missing or empty support payload: " + ", ".join(missing))
            return [], ["support"]

        if not nonempty(archive, "classes.dex"):
            raise ValueError("Missing or empty engine classes.dex")
        if runtime_id == "reseam":
            abis = set()
            for path in archive.namelist():
                match = re.fullmatch(r"lib/([^/]+)/libreseam-sdk-native[.]so", path)
                if match:
                    if not nonempty(archive, path):
                        raise ValueError(f"Empty Reseam native SDK: {path}")
                    abis.add(match.group(1))
            if not abis:
                raise ValueError("Missing Reseam native SDK")
            return sorted(abis), ["art"]

        host = {"revanced-v21": "revanced21-patcher-core", "revanced-v22": "revanced22-patcher-core",
                "morphe": "upm-patcher-core"}[runtime_id]
        if not nonempty(archive, f"assets/jvm/{host}.jar"):
            raise ValueError("Missing or empty JVM host")
        if runtime_id == "revanced-v21":
            legacy = "assets/runtimes/revanced-legacy-runtime.jar"
            if not nonempty(archive, legacy):
                raise ValueError("Missing or empty v21 legacy archive")
            try:
                with archive.open(legacy) as stream, zipfile.ZipFile(stream) as nested:
                    if not nonempty(nested, "classes.dex"):
                        raise ValueError("Missing or empty v21 legacy ART classes.dex")
                    if not nonempty(nested, "assets/jvm/revanced-legacy-patcher-core.jar"):
                        raise ValueError("Missing or empty v21 legacy JVM host")
            except zipfile.BadZipFile as error:
                raise ValueError("Invalid v21 legacy archive") from error
        return [], ["art", "jvm"]

def runtime_application_metadata(xml):
    """Validate the discovery marker and read only application-level runtime metadata."""
    path, nodes, features = [], [], []
    current = None
    for line in xml.splitlines():
        element = re.match(r"^( *)E: (\S+)", line)
        if element:
            depth = len(element[1])
            while path and path[-1][0] >= depth:
                path.pop()
            path.append((depth, element[2]))
            current = None
            tags = [tag for _, tag in path]
            if tags == ["manifest", "uses-feature"]:
                current = {}
                features.append(current)
            elif tags == ["manifest", "application", "meta-data"]:
                current = {}
                nodes.append(current)
        elif current is not None:
            attr = re.match(r"^\s*A: (?:http://schemas.android.com/apk/res/)?android:"
                            r"(name|value|required)\(0x[0-9a-fA-F]+\)=(.+)$", line)
            if attr:
                current[attr[1]] = attr[2].split(" (Raw: ", 1)[0]

    marker = '"app.universal.patch.manager.patcher.runtime"'
    if [feature.get("required") for feature in features if feature.get("name") == marker] != ["false"]:
        raise ValueError("APK must declare the optional top-level runtime discovery feature")

    values = {}
    for node in nodes:
        name = re.fullmatch(r'"app\.universal\.patch\.manager\.patcher\.runtime\.(kind|upstream|protocol)"',
                            node.get("name", ""))
        if name:
            if name[1] in values:
                raise ValueError(f"Duplicate runtime {name[1]} metadata")
            values[name[1]] = node.get("value", "")
    return values


def prepare(runtime_id, tag, tools):
    item = next(x for x in json.loads((ROOT/"catalog.json").read_text())["plugins"] if x["id"] == runtime_id)
    module = ROOT/MODULES[runtime_id]
    version = dict(line.split("=",1) for line in (module/"version.properties").read_text().splitlines() if "=" in line)
    if tag != runtime_id+"-v"+version["versionName"]:
        raise ValueError("Tag must match version.properties")
    apk = module/"build/outputs/apk/release"/item["assetName"]
    ext = ".bat" if os.name == "nt" else ""
    output = subprocess.check_output([str(tools/("apksigner"+ext)), "verify", "--verbose", "--print-certs", str(apk)], text=True)
    actual = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]+)", output)
    expected = os.environ.get("RUNTIME_SIGNER_SHA256","").replace(":","").lower()
    if not re.fullmatch("[a-f0-9]{64}",expected) or len(actual)!=1 or actual[0].lower()!=expected:
        raise ValueError("Set RUNTIME_SIGNER_SHA256 to the manager release certificate; sign the plugin with that same key")
    aapt = str(tools/("aapt2.exe" if os.name=="nt" else "aapt2"))
    badging = subprocess.check_output([aapt,"dump","badging",str(apk)],text=True)
    pkg = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'",badging)
    if not pkg or pkg.groups() != (item["packageName"],version["versionCode"],version["versionName"]):
        raise ValueError("APK package/version disagrees with catalog")
    xml = subprocess.check_output([aapt,"dump","xmltree",str(apk),"--file","AndroidManifest.xml"],text=True)
    sdk = re.search(r"^(?:minSdkVersion|sdkVersion):'([1-9][0-9]*)'$", badging, re.M)
    if not sdk:
        raise ValueError("Missing numeric APK minimum SDK")
    metadata = runtime_application_metadata(xml)
    if metadata.get("kind") != f'"{item["kind"]}"':
        raise ValueError("APK runtime kind disagrees with catalog")
    upstream = re.fullmatch(r'"([^"]+)"', metadata.get("upstream", ""))
    if not upstream or not upstream[1].strip():
        raise ValueError("Missing upstream engine version metadata")
    # Older managers must skip support packs that cannot run with their installed JVM launcher.
    protocol = metadata.get("protocol", "")
    if not re.fullmatch(r"[1-9][0-9]*", protocol):
        raise ValueError("Missing integer runtime host protocol metadata")
    host_protocol = int(protocol)
    abis, modes = inspect_runtime_payload(runtime_id, host_protocol, apk)
    digest=hashlib.sha256(apk.read_bytes()).hexdigest()
    manifest=dict(schemaVersion=1,id=runtime_id,kind=item["kind"],packageName=item["packageName"],assetName=item["assetName"],version=version["versionName"],versionCode=int(version["versionCode"]),upstreamVersion=upstream.group(1),sha256=digest,size=apk.stat().st_size,minHostProtocol=host_protocol,maxHostProtocol=host_protocol,minSdk=int(sdk[1]),abis=abis,executionModes=modes)
    dest=ROOT/"runtime-release-assets"/runtime_id
    dest.mkdir(parents=True,exist_ok=True)
    # Both bootstrap and semantic release upload this directory. Refuse stale files rather
    # than publishing them alongside the verified APK or deleting the caller's files.
    expected_assets = {apk.name, "runtime-icon.svg", "runtime-release.json", "SHA256SUMS"}
    unexpected = sorted(path.name for path in dest.iterdir()
                        if path.name not in expected_assets or path.is_symlink() or not path.is_file())
    if unexpected:
        raise ValueError("Unexpected release staging entries: " + ", ".join(unexpected))
    shutil.copy2(apk,dest/apk.name)
    (dest/"runtime-icon.svg").unlink(missing_ok=True)
    export_app_icon(module, dest/"runtime-icon.svg")
    (dest/"runtime-release.json").write_text(json.dumps(manifest,indent=2)+"\n")
    (dest/"SHA256SUMS").write_text(digest+"  "+apk.name+"\n")
    print("Prepared",tag,"at",dest)
    return dest
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("runtime_id",choices=MODULES)
    p.add_argument("--tag",required=True)
    p.add_argument("--build-tools",type=Path,required=True)
    a=p.parse_args(); prepare(a.runtime_id,a.tag,a.build_tools)
