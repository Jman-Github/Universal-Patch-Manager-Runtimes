"""Inspect standalone plugin archives after a release build."""
from pathlib import Path
import io,json,zipfile
ROOT=Path(__file__).resolve().parents[2]
modules={"revanced-v21":"revanced.v21-runtime-plugin","revanced-v22":"revanced.v22-runtime-plugin","morphe":"morphe-runtime","reseam":"reseam-runtime","shared-support":"shared-support"}
for item in json.loads((ROOT/"catalog.json").read_text())["plugins"]:
    apk=ROOT/modules[item["id"]]/"build/outputs/apk/release"/item["assetName"]
    with zipfile.ZipFile(apk) as archive:
        names=set(archive.namelist())
        if item["id"]=="shared-support":
            assert archive.getinfo("assets/jvm/modules.xz").file_size > 0
            abis = ("arm64-v8a", "armeabi-v7a", "x86_64")
            images = [name for name in archive.namelist() if name.startswith("assets/jvm/") and name.endswith(".zip.xz")]
            assert sorted(images) == sorted(f"assets/jvm/bionic-jdk-25.0.5.1-3/{abi}.zip.xz" for abi in abis), images
            assert all(archive.getinfo(name).file_size > 0 for name in images)
            for abi in abis:
                if abi != "arm64-v8a":
                    assert archive.getinfo(f"assets/jvm/{abi}.modules.delta.xz").file_size > 0
            assert "assets/jvm/tools-patcher-core.jar" in names
        else:
            assert archive.getinfo("classes.dex").file_size > 0
        for name in names:
            if name.startswith("assets/jvm/") and name.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(archive.read(name))) as host:
                    assert any(x.startswith("frameworks/") for x in host.namelist()),(apk,name)
    print("PASS:",item["id"])
