#!/usr/bin/env python3
"""Publish a built Paper plugin JAR to Modrinth and Hangar using Python stdlib.

Uses no third-party runtime dependencies so CI workflows stay minimal and easy
to audit under OpenSSF Scorecard.
"""

from __future__ import annotations

import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any

DEFAULT_MODRINTH_API = "https://api.modrinth.com/v2"
DEFAULT_HANGAR_API = "https://hangar.papermc.io/api/v1"
DEFAULT_REPO = "KevinTCoughlin/deathban-pro"
DEFAULT_PLUGIN_NAME = "DeathBan Pro"
DEFAULT_SLUG = "deathban-pro"
DEFAULT_GAME_VERSIONS = "26.3"
DEFAULT_MODRINTH_LOADERS = "paper"
DEFAULT_MODRINTH_OPTIONAL_DEPS = "lKEzGugV"  # PlaceholderAPI
DEFAULT_HANGAR_OPTIONAL_DEPS = "PlaceholderAPI:1289"
DEFAULT_HANGAR_PRERELEASE_CHANNEL = "Snapshot"
HTTP_TIMEOUT_SECONDS = 60

# Matches Markdown links [label](target) while skipping images ![alt](...)
# and targets that already have a scheme, root path, or anchor.
RELATIVE_LINK_RE = re.compile(
    r"(?<!!)\[([^\]]+)\]\((?!(?i:https?://|mailto:)|#|/)([^)\s]+)\)"
)


@dataclass(frozen=True)
class PublishConfig:
    jar_path: Path
    version: str
    plugin_name: str
    is_prerelease: bool
    changelog: str
    github_repo: str
    game_versions: list[str]
    modrinth_token: str
    modrinth_slug: str
    modrinth_api_url: str
    modrinth_loaders: list[str]
    optional_modrinth_deps: list[str]
    hangar_api_token: str
    hangar_slug: str
    hangar_api_url: str
    hangar_prerelease_channel: str
    optional_hangar_deps: list[tuple[str, int]]
    require_secrets: bool
    step_summary_path: Path | None


def parse_csv(raw: str) -> list[str]:
    return [item.strip() for item in raw.split(",") if item.strip()]


def parse_hangar_deps(raw: str) -> list[tuple[str, int]]:
    deps: list[tuple[str, int]] = []
    for entry in parse_csv(raw):
        if ":" not in entry:
            raise ValueError(
                f"Invalid OPTIONAL_HANGAR_DEPS entry {entry!r}; expected Name:ProjectId"
            )
        name, raw_id = entry.split(":", 1)
        name = name.strip()
        project_id = int(raw_id.strip())
        if not name or project_id <= 0:
            raise ValueError(f"Invalid OPTIONAL_HANGAR_DEPS entry {entry!r}")
        deps.append((name, project_id))
    return deps


def rewrite_relative_links(markdown: str, github_repo: str, branch: str = "main") -> str:
    """Turn repo-relative Markdown links into GitHub blob URLs for external registries."""
    base = f"https://github.com/{github_repo}/blob/{branch}/"

    def _replace(match: re.Match[str]) -> str:
        label = match.group(1)
        target = re.sub(r"^(?:\./)+", "", match.group(2))
        return f"[{label}]({base}{target})"

    return RELATIVE_LINK_RE.sub(_replace, markdown)


def modrinth_version_type(version: str, is_prerelease: bool) -> str:
    if not is_prerelease:
        return "release"
    if "alpha" in version.lower():
        return "alpha"
    return "beta"


def hangar_channel_name(is_prerelease: bool, prerelease_channel: str) -> str:
    if not is_prerelease:
        return "Release"
    return prerelease_channel or DEFAULT_HANGAR_PRERELEASE_CHANNEL


def scrub_secrets(text: str, *secrets: str) -> str:
    cleaned = text
    for secret in secrets:
        if secret:
            cleaned = cleaned.replace(secret, "[REDACTED]")
            encoded = urllib.parse.quote(secret, safe="")
            if encoded:
                cleaned = cleaned.replace(encoded, "[REDACTED]")
    return cleaned


def build_multipart(
    parts: list[tuple[str, str | None, str, bytes]],
) -> tuple[bytes, str]:
    """Encode RFC 7578 multipart/form-data payload and return (body, content_type)."""
    boundary = f"----RegistryPublishBoundary{uuid.uuid4().hex}"
    chunks: list[bytes] = []
    for name, filename, content_type, data in parts:
        chunks.append(f"--{boundary}\r\n".encode("ascii"))
        if filename is not None:
            safe_filename = filename.replace('"', "")
            disp = f'Content-Disposition: form-data; name="{name}"; filename="{safe_filename}"\r\n'
        else:
            disp = f'Content-Disposition: form-data; name="{name}"\r\n'
        chunks.append(disp.encode("utf-8"))
        chunks.append(f"Content-Type: {content_type}\r\n\r\n".encode("ascii"))
        chunks.append(data)
        chunks.append(b"\r\n")
    chunks.append(f"--{boundary}--\r\n".encode("ascii"))
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def http_request(
    method: str,
    url: str,
    *,
    headers: dict[str, str] | None = None,
    data: bytes | None = None,
    secrets: tuple[str, ...] = (),
) -> tuple[int, bytes]:
    req = urllib.request.Request(url, data=data, headers=headers or {}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT_SECONDS) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        try:
            body = exc.read()
            return exc.code, body
        finally:
            exc.close()
    except urllib.error.URLError as exc:
        msg = scrub_secrets(str(exc), *secrets)
        raise RuntimeError(f"{method} {scrub_secrets(url, *secrets)} failed: {msg}") from None


def publish_modrinth(cfg: PublishConfig) -> str:
    if not cfg.modrinth_token:
        return "skipped (MODRINTH_TOKEN not set)"

    base = cfg.modrinth_api_url.rstrip("/")
    ua = f"{cfg.github_repo}/{cfg.version} (https://github.com/{cfg.github_repo})"
    auth_headers = {
        "Authorization": cfg.modrinth_token,
        "User-Agent": ua,
    }

    slug_q = urllib.parse.quote(cfg.modrinth_slug, safe="")
    status, body = http_request(
        "GET",
        f"{base}/project/{slug_q}",
        headers=auth_headers,
        secrets=(cfg.modrinth_token,),
    )
    if status != 200:
        detail = scrub_secrets(body.decode("utf-8", errors="replace"), cfg.modrinth_token)
        raise RuntimeError(f"Modrinth project lookup failed (HTTP {status}): {detail}")

    project_id = json.loads(body.decode("utf-8"))["id"]

    version_q = urllib.parse.quote(cfg.version, safe="")
    status, body = http_request(
        "GET",
        f"{base}/project/{project_id}/version/{version_q}",
        headers=auth_headers,
        secrets=(cfg.modrinth_token,),
    )
    if status == 200:
        return "skipped (already exists)"
    if status != 404:
        detail = scrub_secrets(body.decode("utf-8", errors="replace"), cfg.modrinth_token)
        raise RuntimeError(
            f"Modrinth version lookup failed (HTTP {status}): {detail}"
        )

    payload: dict[str, Any] = {
        "name": f"{cfg.plugin_name} {cfg.version}",
        "version_number": cfg.version,
        "project_id": project_id,
        "changelog": cfg.changelog,
        "dependencies": [
            {"project_id": dep_id, "dependency_type": "optional"}
            for dep_id in cfg.optional_modrinth_deps
        ],
        "game_versions": cfg.game_versions,
        "version_type": modrinth_version_type(cfg.version, cfg.is_prerelease),
        "loaders": cfg.modrinth_loaders,
        "featured": True,
        "file_parts": ["_0"],
        "primary_file": "_0",
    }

    jar_bytes = cfg.jar_path.read_bytes()
    mp_body, mp_ct = build_multipart(
        [
            ("data", None, "application/json", json.dumps(payload).encode("utf-8")),
            ("_0", cfg.jar_path.name, "application/java-archive", jar_bytes),
        ]
    )

    upload_headers = dict(auth_headers)
    upload_headers["Content-Type"] = mp_ct
    status, body = http_request(
        "POST",
        f"{base}/version",
        headers=upload_headers,
        data=mp_body,
        secrets=(cfg.modrinth_token,),
    )
    if status not in (200, 201):
        detail = scrub_secrets(body.decode("utf-8", errors="replace"), cfg.modrinth_token)
        raise RuntimeError(f"Modrinth upload failed (HTTP {status}): {detail}")

    return f"published ({payload['version_type']})"


def publish_hangar(cfg: PublishConfig) -> str:
    if not cfg.hangar_api_token:
        return "skipped (HANGAR_API_TOKEN not set)"

    base = cfg.hangar_api_url.rstrip("/")
    ua = f"{cfg.github_repo}/{cfg.version} (https://github.com/{cfg.github_repo})"
    slug_q = urllib.parse.quote(cfg.hangar_slug, safe="")
    version_q = urllib.parse.quote(cfg.version, safe="")

    status, body = http_request(
        "GET",
        f"{base}/projects/{slug_q}/versions/{version_q}",
        headers={"User-Agent": ua},
        secrets=(cfg.hangar_api_token,),
    )
    if status == 200:
        return "skipped (already exists)"
    if status != 404:
        detail = scrub_secrets(body.decode("utf-8", errors="replace"), cfg.hangar_api_token)
        raise RuntimeError(f"Hangar version lookup failed (HTTP {status}): {detail}")

    auth_query = urllib.parse.urlencode({"apiKey": cfg.hangar_api_token})
    status, body = http_request(
        "POST",
        f"{base}/authenticate?{auth_query}",
        headers={"User-Agent": ua},
        data=b"",
        secrets=(cfg.hangar_api_token,),
    )
    if status != 200:
        detail = scrub_secrets(body.decode("utf-8", errors="replace"), cfg.hangar_api_token)
        raise RuntimeError(f"Hangar authentication failed (HTTP {status}): {detail}")

    jwt = json.loads(body.decode("utf-8"))["token"]
    channel = hangar_channel_name(cfg.is_prerelease, cfg.hangar_prerelease_channel)

    plugin_deps = [
        {
            "name": dep_name,
            "projectId": dep_id,
            "required": False,
            "platform": "PAPER",
            "externalUrl": None,
        }
        for dep_name, dep_id in cfg.optional_hangar_deps
    ]

    version_upload: dict[str, Any] = {
        "version": cfg.version,
        "pluginDependencies": {"PAPER": plugin_deps},
        "platformDependencies": {"PAPER": cfg.game_versions},
        "description": cfg.changelog,
        "files": [{"platforms": ["PAPER"], "externalUrl": None}],
        "channel": channel,
    }

    jar_bytes = cfg.jar_path.read_bytes()
    mp_body, mp_ct = build_multipart(
        [
            (
                "versionUpload",
                None,
                "application/json",
                json.dumps(version_upload).encode("utf-8"),
            ),
            ("files", cfg.jar_path.name, "application/java-archive", jar_bytes),
        ]
    )

    status, body = http_request(
        "POST",
        f"{base}/projects/{slug_q}/upload",
        headers={
            "Authorization": f"HangarAuth {jwt}",
            "User-Agent": ua,
            "Content-Type": mp_ct,
        },
        data=mp_body,
        secrets=(cfg.hangar_api_token, jwt),
    )
    if status not in (200, 201):
        detail = scrub_secrets(
            body.decode("utf-8", errors="replace"), cfg.hangar_api_token, jwt
        )
        raise RuntimeError(f"Hangar upload failed (HTTP {status}): {detail}")

    return f"published ({channel})"


def load_config(env: dict[str, str] | None = None) -> PublishConfig:
    src = env if env is not None else dict(os.environ)

    jar_raw = src.get("PLUGIN_JAR", "").strip()
    version = src.get("PLUGIN_VERSION", "").strip()
    prerelease_raw = src.get("IS_PRERELEASE", "").strip()

    if not jar_raw:
        raise ValueError("PLUGIN_JAR is required")
    jar_path = Path(jar_raw)
    if not jar_path.is_file():
        raise ValueError(f"PLUGIN_JAR does not exist: {jar_path}")
    if not version:
        raise ValueError("PLUGIN_VERSION is required")
    if prerelease_raw not in ("0", "1"):
        raise ValueError("IS_PRERELEASE must be '0' or '1'")

    github_repo = src.get("GITHUB_REPO", DEFAULT_REPO).strip() or DEFAULT_REPO
    changelog_file = src.get("CHANGELOG_FILE", "").strip()
    if changelog_file and Path(changelog_file).is_file():
        raw_notes = Path(changelog_file).read_text(encoding="utf-8").strip()
    else:
        raw_notes = ""
    if not raw_notes:
        raw_notes = f"Release {version}"
    changelog = rewrite_relative_links(raw_notes, github_repo)

    game_versions = parse_csv(src.get("GAME_VERSIONS", DEFAULT_GAME_VERSIONS))
    if not game_versions:
        raise ValueError("GAME_VERSIONS must contain at least one Minecraft version")

    loaders = parse_csv(src.get("MODRINTH_LOADERS", DEFAULT_MODRINTH_LOADERS))
    if not loaders:
        raise ValueError("MODRINTH_LOADERS must contain at least one loader")

    opt_modrinth = parse_csv(
        src.get("OPTIONAL_MODRINTH_DEPS", DEFAULT_MODRINTH_OPTIONAL_DEPS)
    )
    opt_hangar = parse_hangar_deps(
        src.get("OPTIONAL_HANGAR_DEPS", DEFAULT_HANGAR_OPTIONAL_DEPS)
    )

    summary_raw = src.get("GITHUB_STEP_SUMMARY", "").strip()

    return PublishConfig(
        jar_path=jar_path,
        version=version,
        plugin_name=src.get("PLUGIN_NAME", DEFAULT_PLUGIN_NAME).strip()
        or DEFAULT_PLUGIN_NAME,
        is_prerelease=(prerelease_raw == "1"),
        changelog=changelog,
        github_repo=github_repo,
        game_versions=game_versions,
        modrinth_token=src.get("MODRINTH_TOKEN", "").strip(),
        modrinth_slug=src.get("MODRINTH_SLUG", DEFAULT_SLUG).strip() or DEFAULT_SLUG,
        modrinth_api_url=src.get("MODRINTH_API_URL", DEFAULT_MODRINTH_API).strip()
        or DEFAULT_MODRINTH_API,
        modrinth_loaders=loaders,
        optional_modrinth_deps=opt_modrinth,
        hangar_api_token=src.get("HANGAR_API_TOKEN", "").strip(),
        hangar_slug=src.get("HANGAR_SLUG", DEFAULT_SLUG).strip() or DEFAULT_SLUG,
        hangar_api_url=src.get("HANGAR_API_URL", DEFAULT_HANGAR_API).strip()
        or DEFAULT_HANGAR_API,
        hangar_prerelease_channel=src.get(
            "HANGAR_PRERELEASE_CHANNEL", DEFAULT_HANGAR_PRERELEASE_CHANNEL
        ).strip()
        or DEFAULT_HANGAR_PRERELEASE_CHANNEL,
        optional_hangar_deps=opt_hangar,
        require_secrets=(src.get("REQUIRE_SECRETS", "0").strip() == "1"),
        step_summary_path=Path(summary_raw) if summary_raw else None,
    )


def write_summary(cfg: PublishConfig, modrinth_status: str, hangar_status: str) -> None:
    if cfg.step_summary_path is None:
        return
    m_chan = modrinth_version_type(cfg.version, cfg.is_prerelease)
    h_chan = hangar_channel_name(cfg.is_prerelease, cfg.hangar_prerelease_channel)
    lines = [
        f"### Plugin Registry Publish (`{cfg.version}`)",
        "",
        "| Registry | Channel | Status |",
        "| --- | --- | --- |",
        f"| Modrinth (`{cfg.modrinth_slug}`) | `{m_chan}` | {modrinth_status} |",
        f"| Hangar (`{cfg.hangar_slug}`) | `{h_chan}` | {hangar_status} |",
        "",
    ]
    with cfg.step_summary_path.open("a", encoding="utf-8") as fh:
        fh.write("\n".join(lines))


def run(env: dict[str, str] | None = None) -> int:
    cfg = load_config(env)

    if cfg.require_secrets and not cfg.modrinth_token and not cfg.hangar_api_token:
        write_summary(
            cfg,
            "failed (MODRINTH_TOKEN not set)",
            "failed (HANGAR_API_TOKEN not set)",
        )
        print(
            "Error: neither MODRINTH_TOKEN nor HANGAR_API_TOKEN is configured.",
            file=sys.stderr,
        )
        return 1

    modrinth_status = publish_modrinth(cfg)
    print(f"Modrinth ({cfg.modrinth_slug} {cfg.version}): {modrinth_status}")

    hangar_status = publish_hangar(cfg)
    print(f"Hangar ({cfg.hangar_slug} {cfg.version}): {hangar_status}")

    write_summary(cfg, modrinth_status, hangar_status)
    return 0


def main() -> int:
    try:
        return run()
    except Exception as exc:
        print(f"Publish failed: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
