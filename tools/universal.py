"""Run via gradlew universalJar with Python 3.10+ and Git installed."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib.request import urlopen
from zipfile import ZIP_DEFLATED, ZipFile


BUILD = Path("build/compat")
DEPS = BUILD / "deps"
VARIANTS = {
    "26.1": ("26.1.2", "4e618f09a0c649dde3fdf829df443ce0b8831e65", "0.152.1+26.1.2", [
        "bEpr0Arc/versions/aH9GKnoY/litematica-fabric-26.1.2-0.27.15.jar",
        "GcWjdA9I/versions/DbwDFxI9/malilib-fabric-26.1.2-0.28.13.jar",
        "mOgUt4GM/versions/CKhti9T9/modmenu-18.1.0-beta.2.jar",
    ]),
    "26.3": ("26.3", "e877b6a07acd633fb3bb475002175cec036e7b87", "0.169.4+26.3", [
        "bEpr0Arc/versions/wY6SgUwn/litematica-fabric-26.3-0.29.2.jar",
        "GcWjdA9I/versions/231JjEDd/malilib-fabric-26.3-0.30.3.jar",
        "mOgUt4GM/versions/l3vdx2pJ/modmenu-21.0.3.jar",
    ]),
}


def dependency(url, offline, name=None):
    path = DEPS / (name or url.rsplit("/", 1)[1])
    if not path.exists():
        if offline:
            raise FileNotFoundError(f"Missing {path}. Run universalJar once online.")
        with tempfile.TemporaryDirectory(dir=DEPS) as folder:
            download = Path(folder) / path.name
            with urlopen(url, timeout=90) as response, download.open("wb") as output:
                shutil.copyfileobj(response, output)
            with ZipFile(download) as jar:
                if jar.testzip() is not None:
                    raise ValueError(f"Invalid jar {url}")
            download.replace(path)
    return path


def classpath(version, cache, offline):
    game, sha1, api, mods = VARIANTS[version]
    client = cache / game / "minecraft-client.jar"
    if not client.exists():
        client = dependency(f"https://piston-data.mojang.com/v1/objects/{sha1}/client.jar",
                            offline, f"minecraft-{game}.jar")
    if hashlib.sha1(client.read_bytes()).hexdigest() != sha1:
        raise ValueError(f"Unexpected game jar {client}")
    jars = [client]
    for mod in mods:
        jars.append(dependency("https://cdn.modrinth.com/data/" + mod, offline))
    fabric = dependency(f"https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/{api}/fabric-api-{api}.jar", offline)
    with ZipFile(fabric) as jar:
        for entry in json.loads(jar.read("fabric.mod.json"))["jars"]:
            jars.append(Path(jar.extract(entry["file"], DEPS / fabric.stem)))
    for name in Path("build/base-classpath.txt").read_text(encoding="utf-8").split(os.pathsep):
        path = Path(name)
        if path.name.startswith(("minecraft-", "malilib-", "litematica-", "modmenu-")):
            continue
        if path.name.startswith("fabric-") and not path.name.startswith("fabric-loader-"):
            continue
        jars.append(path)
    return os.pathsep.join(jar.resolve().as_posix() for jar in jars)


def compile_variant(version, cache, javac, offline):
    output = BUILD / version
    sources = output / "sources"
    classes = output / "classes"
    for folder in (sources, classes):
        if folder.exists():
            shutil.rmtree(folder)
    shutil.copytree("src/main/java", sources)
    subprocess.run(["git", "apply", "--ignore-space-change", "--directory=" + sources.as_posix(),
                    f"compat/{version}.patch"], check=True)
    args = output / "javac.args"
    with args.open("w", encoding="utf-8") as stream:
        print("-proc:none -encoding UTF-8 --release 25", file=stream)
        print(f'-d "{classes.as_posix()}" -cp "{classpath(version, cache, offline)}"', file=stream)
        for source in sorted(sources.rglob("*.java")):
            print(f'"{source.as_posix()}"', file=stream)
    subprocess.run([javac, "@" + str(args)], check=True)
    return classes


def bundle(base, cache, javac, offline):
    DEPS.mkdir(parents=True, exist_ok=True)
    with ZipFile(base) as jar:
        original = json.loads(jar.read("fabric.mod.json"))
        resources = {name: jar.read(name) for name in jar.namelist()
                     if not name.endswith(("/", ".class")) and name != "fabric.mod.json"}
    release = original["version"].split("-mc")[0]
    target = base.parent / f"autocarpet-{release}-26.1-26.3.jar"
    wrapper = {
        "schemaVersion": 1, "id": "autocarpet_bundle", "version": release,
        "name": "AutoCarpetMaps Universal", "environment": "client",
        "custom": {"modmenu": {"badges": ["library"]}},
        "depends": {"minecraft": ">=26.1 <26.4-", "autocarpet": "*", "java": ">=25"},
        "jars": [],
    }
    with tempfile.TemporaryDirectory(dir=BUILD) as folder:
        temp = Path(folder) / target.name
        with ZipFile(temp, "w", ZIP_DEFLATED) as outer:
            for version in ("26.1", "26.2", "26.3"):
                variant = base
                if version in VARIANTS:
                    classes = compile_variant(version, cache, javac, offline)
                    variant = Path(folder) / f"autocarpet-{version}.jar"
                    metadata = dict(original, version=f"{release}-mc{version}")
                    metadata["depends"] = dict(original["depends"], minecraft=f"~{version}")
                    with ZipFile(variant, "w", ZIP_DEFLATED) as inner:
                        inner.writestr("fabric.mod.json", json.dumps(metadata))
                        for name, data in resources.items():
                            inner.writestr(name, data)
                        for file in sorted(classes.rglob("*.class")):
                            inner.write(file, file.relative_to(classes).as_posix())
                name = f"META-INF/jars/autocarpet-{version}.jar"
                outer.write(variant, name)
                wrapper["jars"].append({"file": name})
            outer.writestr("fabric.mod.json", json.dumps(wrapper))
        temp.replace(target)
    print(target)


if __name__ == "__main__":
    bundle(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3], sys.argv[4] == "true")
