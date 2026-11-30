"""Tests for the mecha command tree resolution."""

import json
from pathlib import Path

import pytest
from mecha import Mecha

from mcward.mecha import plugin


@pytest.fixture
def resources(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    """A resources directory with sparse tree versions, like the shipped package."""
    for version in ("1.1.0", "1.2.3", "1.10.0"):
        (tmp_path / f"{version}.json").write_text("{}", encoding="utf-8")
    monkeypatch.setattr(plugin, "RESOURCES_DIR", tmp_path)
    return tmp_path


@pytest.mark.parametrize(
    ("version", "expected"),
    [
        (None, "1.10.0"),
        ("*", "1.10.0"),
        ("latest", "1.10.0"),
        ("1.1", "1.1.0"),
        ("1.1.0", "1.1.0"),
        # Versions without their own tree resolve to the closest older one
        ("1.2.0", "1.1.0"),
        ("1.2.3", "1.2.3"),
        ("1.2.9", "1.2.3"),
        ("1.5.0", "1.2.3"),
        ("1.10.0", "1.10.0"),
        ("2.0.0", "1.10.0"),
        # A bare major.minor pin covers its whole line
        ("1.2", "1.2.3"),
        ("1.10", "1.10.0"),
        # Mc build metadata is ignored
        ("1.2.3+26.2", "1.2.3"),
        (1.1, "1.1.0"),
        # Missing or wildcard components mean newest in that line
        ("1", "1.10.0"),
        ("1.x", "1.10.0"),
        ("1.*", "1.10.0"),
        ("1.2.x", "1.2.3"),
        ("v1.2.3", "1.2.3"),
    ],
)
def test_resolution(resources: Path, version: str | None, expected: str) -> None:
    assert plugin._command_tree(version) == resources / f"{expected}.json"


@pytest.mark.parametrize("version", ["1.0", "1.0.9", "0.9.0"])
def test_older_than_any_tree(resources: Path, version: str) -> None:
    with pytest.raises(ValueError, match="No ward command tree"):
        plugin._command_tree(version)


@pytest.mark.parametrize("version", ["abc", "", ">=1.2", "1.2.3.4", "1.x.3", "x.2"])
def test_invalid_version(resources: Path, version: str) -> None:
    with pytest.raises(ValueError, match="Invalid ward version"):
        plugin._command_tree(version)


def test_tree_mecha_cannot_read_is_skipped(resources: Path) -> None:
    """Minecraft 26.4 describes an argument without a parser."""
    message = {"type": "argument", "argument": {"type": "minecraft:component"}}
    tree = {
        "type": "root",
        "children": {"log": {"type": "literal", "children": {"message": message}}},
    }
    (resources / "1.11.0.json").write_text(json.dumps(tree), encoding="utf-8")

    assert plugin._command_tree(None) == resources / "1.10.0.json"
    assert plugin._command_tree("1.11.0") == resources / "1.10.0.json"


def test_mecha_parses_with_the_default_tree() -> None:
    mc = Mecha()
    mc.spec.add_commands(json.loads(plugin._command_tree(None).read_text(encoding="utf-8")))

    mc.parse("assert score #value ward matches 1\nawait delay 1t\n")
