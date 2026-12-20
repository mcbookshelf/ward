"""The rules of tools/release.py that decide between a new release and one more game version."""

import importlib
import zipfile
from pathlib import Path
from types import ModuleType

import pytest

TOOLS = Path(__file__).resolve().parents[3] / "tools"


@pytest.fixture
def release(monkeypatch: pytest.MonkeyPatch) -> ModuleType:
    monkeypatch.syspath_prepend(str(TOOLS))
    return importlib.import_module("release")


@pytest.mark.parametrize(
    ("previous", "version", "minecraft", "expected"),
    [
        ("v1.6.1+26.4-pre-1", "1.6.1", "26.4-pre-2", True),
        ("v1.6.1+26.4", "1.6.1", "26.4.1-rc-1", True),
        ("v1.6.1+26.4", "1.6.1", "26.4.1", True),
        ("v1.6.1+26.4-rc-1", "1.6.1", "26.4", False),
        ("v1.6.1+26.4", "1.6.2", "26.4.1", False),
    ],
)
def test_can_reuse(
    release: ModuleType, previous: str, version: str, minecraft: str, expected: bool
) -> None:
    assert release.can_reuse(previous, version, minecraft) is expected


def test_same_contents_ignores_the_manifest(release: ModuleType, tmp_path: Path) -> None:
    def jar(name: str, minecraft: str, tree: str) -> Path:
        with zipfile.ZipFile(tmp_path / name, "w") as file:
            file.writestr("META-INF/MANIFEST.MF", f"Fabric-Minecraft-Version: {minecraft}")
            file.writestr("ward.commands.json", tree)
        return tmp_path / name

    first = jar("a.jar", "26.4", "{}")
    assert release.same_contents(first, jar("b.jar", "26.4.1", "{}"))
    assert not release.same_contents(first, jar("c.jar", "26.4", '{"children": {}}'))
