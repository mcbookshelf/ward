"""Publish the versions of the tree that have no tag; the tag comes last, so rerun on failure."""

import argparse
import io
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import IO

import httpx

ROOT = Path(__file__).resolve().parent.parent

MODRINTH_API = "https://api.modrinth.com/v2"
FABRIC_META = "https://meta.fabricmc.net/v2"
PROJECT_ID = "arCLMKiz"  # https://modrinth.com/mod/ward
FABRIC_API_ID = "P7dR8mSH"  # https://modrinth.com/mod/fabric-api

# Modrinth's API rules require a uniquely identifying user agent
USER_AGENT = "mcbookshelf/ward release scripts (github.com/mcbookshelf/ward)"

REPOSITORY = "https://github.com/mcbookshelf/ward"
PULL_REQUEST = re.compile(r"\(#(\d+)\)$")
COMMAND_TREES = "packages/mcward-beet/src/mcward/mecha/resources"
# A commit shows in the notes of each stream whose files it touched
STREAM_PATHS = {
    "python": ["packages", "pyproject.toml"],
    "java": ["src", "gradle.properties", "build.gradle", "settings.gradle", "gradle"],
}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name, what in (("python", "mcward packages"), ("java", "ward mod")):
        command = commands.add_parser(name, help=f"Release the {what}")
        command.add_argument("--dry-run", action="store_true", help="Only print the decision")

    args = parser.parse_args()
    os.chdir(ROOT)
    if args.command == "python":
        return release_python(args.dry_run)
    return release_java(args.dry_run)


def release_python(dry_run: bool) -> int:
    """Publish the mcward packages to PyPI when their version has no tag yet."""
    version = read_version(ROOT / "pyproject.toml")
    tag = f"v{version}"
    previous = last_tag("v[0-9]*", exclude="v*+*")

    if (skip := check_released("python", tag, previous, dry_run)) is not None:
        return skip

    # Stale artifacts of older versions must never reach `uv publish dist/*`
    shutil.rmtree(ROOT / "dist", ignore_errors=True)
    subprocess.run(["uv", "build", "--all-packages"], check=True)
    # One OIDC token covers every project; --check-url skips files already uploaded
    subprocess.run(["uv", "publish", "--check-url", "https://pypi.org/simple/"], check=True)

    notes = release_notes("python", previous)
    create_release(tag, f"mcward {version}", notes, assets=sorted(ROOT.glob("dist/*")))
    print(f"python: released {tag}")
    return 0


def release_java(dry_run: bool) -> int:
    """Publish the built mod, or add this Minecraft to the last release if nothing changed."""
    version = read_gradle_property("mod_version")
    minecraft = read_gradle_property("minecraft_version")
    tag = f"v{version}+{minecraft}"
    previous = last_tag("v[0-9]*+*")

    reusable = None
    if previous and not tag_exists(tag) and can_reuse(previous, version, minecraft):
        reusable = modrinth_release(previous.removeprefix("v"))
    if reusable and minecraft in reusable["game_versions"]:
        print(f"java: {previous} already supports {minecraft}")
        return 0
    if reusable and dry_run:
        print(f"java: would add {minecraft} to {previous} if the jar did not change, else:")

    if (skip := check_released("java", tag, previous, dry_run)) is not None:
        return skip

    gradlew = str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    subprocess.run([gradlew, "build"], check=True)
    jar = mod_jar()

    if reusable and same_contents(jar, download_jar(reusable)):
        add_game_version(reusable, minecraft)
        print(f"java: added {minecraft} to {previous}")
        return 0

    notes = release_notes("java", previous)
    publish_modrinth(version, minecraft, jar, changelog=notes)

    # Snapshot builds are prereleases
    prerelease = "-" in minecraft
    create_release(tag, f"Ward {version}+{minecraft}", notes, assets=[jar], prerelease=prerelease)
    print(f"java: released {tag}")
    return 0


def can_reuse(previous: str, version: str, minecraft: str) -> bool:
    """Whether the previous release may take this Minecraft; a full release never joins a beta."""
    mod, _, supported = previous.removeprefix("v").partition("+")
    return mod == version and ("-" in minecraft or "-" not in supported)


def same_contents(jar: Path | IO[bytes], other: Path | IO[bytes]) -> bool:
    """Whether two jars hold the same files; the manifest names the Minecraft of the build."""

    def contents(file: Path | IO[bytes]) -> dict[str, bytes]:
        with zipfile.ZipFile(file) as archive:
            names = set(archive.namelist()) - {"META-INF/MANIFEST.MF"}
            return {name: archive.read(name) for name in names}

    return contents(jar) == contents(other)


def check_released(stream: str, tag: str, previous: str | None, dry_run: bool) -> int | None:
    """The early-exit code when there is nothing to do, or None to proceed."""
    if tag_exists(tag):
        print(f"{stream}: {tag} already released")
        return 0
    if dry_run:
        print(f"{stream}: would release {tag} (previous: {previous or 'none'}) with the notes:")
        print(release_notes(stream, previous), end="")
        return 0
    return None


def modrinth_release(number: str) -> dict | None:
    """The Modrinth version with this number."""
    with httpx.Client(timeout=30, headers={"User-Agent": USER_AGENT}) as client:
        published = get_json(client, f"{MODRINTH_API}/project/{PROJECT_ID}/version")
    return next((entry for entry in published if entry["version_number"] == number), None)


def download_jar(release: dict) -> IO[bytes]:
    url = release["files"][0]["url"]
    response = httpx.get(url, headers={"User-Agent": USER_AGENT}, timeout=120)
    response.raise_for_status()
    return io.BytesIO(response.content)


def add_game_version(release: dict, minecraft: str) -> None:
    """List one more Minecraft on a Modrinth version; the token needs the "write versions" scope."""
    response = httpx.patch(
        f"{MODRINTH_API}/version/{release['id']}",
        headers={"User-Agent": USER_AGENT, "Authorization": modrinth_token()},
        json={"game_versions": [*release["game_versions"], minecraft]},
        timeout=30,
    )
    if response.is_error:
        raise SystemExit(
            f"release: modrinth update failed ({response.status_code}): {response.text}"
        )


def modrinth_token() -> str:
    if not (token := os.environ.get("MODRINTH_TOKEN", "")):
        raise SystemExit("release: MODRINTH_TOKEN is required")
    return token


def publish_modrinth(version: str, minecraft: str, jar: Path, changelog: str) -> None:
    """Upload the jar as a new Modrinth version, skipping an already published one."""
    number = f"{version}+{minecraft}"
    headers = {"User-Agent": USER_AGENT, "Authorization": modrinth_token()}

    with httpx.Client(base_url=MODRINTH_API, headers=headers, timeout=120) as client:
        published = client.get(f"/project/{PROJECT_ID}/version")
        published.raise_for_status()
        if any(entry["version_number"] == number for entry in published.json()):
            print(f"modrinth: {number} already published")
            return

        data = {
            "project_id": PROJECT_ID,
            "name": f"[{minecraft}] Ward {version}",
            "version_number": number,
            "changelog": changelog,
            "game_versions": [minecraft],
            "version_type": "beta" if "-" in minecraft else "release",
            "loaders": ["fabric"],
            "featured": False,
            "dependencies": [{"project_id": FABRIC_API_ID, "dependency_type": "required"}],
            "file_parts": ["file"],
            "primary_file": "file",
        }
        response = client.post(
            "/version",
            data={"data": json.dumps(data)},
            files={"file": (jar.name, jar.read_bytes(), "application/java-archive")},
        )
        if response.is_error:
            raise SystemExit(
                f"release: modrinth publish failed ({response.status_code}): {response.text}"
            )

    print(f"modrinth: published {number} for {minecraft}")


def release_notes(stream: str, previous: str | None) -> str:
    """The commits since the previous tag that touched the stream's files, one per line."""
    revisions = f"{previous}..HEAD" if previous else "HEAD"
    subjects = _git("log", "--format=%s", revisions, "--", *STREAM_PATHS[stream]).splitlines()
    trees = []
    if stream == "python" and previous:
        added = _git("diff", "--name-only", "--diff-filter=A", revisions, "--", COMMAND_TREES)
        trees = [Path(name).stem for name in added.splitlines()]
    return format_notes(subjects, trees)


def format_notes(subjects: list[str], trees: list[str]) -> str:
    lines = [PULL_REQUEST.sub(rf"([#\1]({REPOSITORY}/pull/\1))", s) for s in subjects]
    lines = [line for line in lines if not line.startswith("chore(release)")]
    lines += [f"Command tree of Ward {version}" for version in trees]
    return "\n".join(f"- {line}" for line in lines or ["No change besides the version"]) + "\n"


def _git(*args: str) -> str:
    command = ["git", *args]
    return subprocess.run(command, cwd=ROOT, check=True, capture_output=True, text=True).stdout


def create_release(
    tag: str,
    title: str,
    notes: str,
    assets: list[Path],
    prerelease: bool = False,
) -> None:
    """Create the GitHub release (and its tag) on the current commit."""
    command = ["gh", "release", "create", tag, "--title", title, "--notes-file", "-"]
    command += ["--target", head()]
    command += ["--prerelease"] if prerelease else []
    command += [str(asset) for asset in assets]
    subprocess.run(command, check=True, input=notes, text=True)


def mod_jar() -> Path:
    """The built mod jar, ignoring the sources and dev variants."""
    jars = [
        jar for jar in ROOT.glob("build/libs/*.jar") if not jar.stem.endswith(("-sources", "-dev"))
    ]
    if len(jars) != 1:
        raise SystemExit(f"release: expected exactly one mod jar, found {jars}")
    return jars[0]


def head() -> str:
    return _git("rev-parse", "HEAD").strip()


def tag_exists(tag: str) -> bool:
    result = subprocess.run(
        ["git", "rev-parse", "--quiet", "--verify", f"refs/tags/{tag}"],
        capture_output=True,
    )
    return result.returncode == 0


def last_tag(pattern: str, exclude: str = "") -> str | None:
    """The newest tag matching the glob that is reachable from HEAD."""
    command = ["git", "describe", "--tags", "--abbrev=0", "--match", pattern]
    result = subprocess.run(
        command + (["--exclude", exclude] if exclude else []),
        capture_output=True,
        text=True,
    )
    return result.stdout.strip() if result.returncode == 0 else None


def get_json(client: httpx.Client, url: str):
    response = client.get(url)
    response.raise_for_status()
    return response.json()


def read_version(pyproject: Path) -> str:
    content = pyproject.read_text(encoding="utf-8")
    if match := re.search(r'^version = "([^"]+)"$', content, re.MULTILINE):
        return match[1]
    raise SystemExit(f"release: no version in {pyproject}")


def read_gradle_property(name: str) -> str:
    content = (ROOT / "gradle.properties").read_text(encoding="utf-8")
    if match := re.search(rf"^{name}=(.+)$", content, re.MULTILINE):
        return match[1].strip()
    raise SystemExit(f"release: {name} not found in gradle.properties")


if __name__ == "__main__":
    sys.exit(main())
