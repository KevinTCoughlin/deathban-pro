#!/usr/bin/env python3
"""Unit tests for scripts/publish_registries.py using a local mock HTTP server."""

from __future__ import annotations

import email.parser
import email.policy
import json
import tempfile
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import publish_registries


def parse_multipart_body(content_type: str, body: bytes) -> dict[str, tuple[str | None, bytes]]:
    raw = f"Content-Type: {content_type}\r\nMIME-Version: 1.0\r\n\r\n".encode("ascii") + body
    msg = email.parser.BytesParser(policy=email.policy.default).parsebytes(raw)
    result: dict[str, tuple[str | None, bytes]] = {}
    for part in msg.iter_parts():
        name = part.get_param("name", header="content-disposition")
        filename = part.get_filename()
        payload = part.get_payload(decode=True) or b""
        if name:
            result[name] = (filename, payload)
    return result


class MockRegistryState:
    def __init__(self) -> None:
        self.existing_modrinth_versions: set[str] = set()
        self.existing_hangar_versions: set[str] = set()
        self.modrinth_uploads: list[dict[str, Any]] = []
        self.hangar_uploads: list[dict[str, Any]] = []
        self.hangar_auth_keys: list[str] = []


def make_handler(state: MockRegistryState) -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, code: int, data: Any) -> None:
            encoded = json.dumps(data).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(encoded)))
            self.end_headers()
            self.wfile.write(encoded)

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path

            if path == "/modrinth/project/deathban-pro":
                self._send_json(200, {"id": "MR123456", "slug": "deathban-pro"})
                return

            if path.startswith("/modrinth/project/MR123456/version/"):
                ver = urllib.parse.unquote(path.rsplit("/", 1)[-1])
                if ver in state.existing_modrinth_versions:
                    self._send_json(200, {"id": "ver1", "version_number": ver})
                else:
                    self._send_json(404, {"error": "not_found"})
                return

            if path.startswith("/hangar/projects/deathban-pro/versions/"):
                ver = urllib.parse.unquote(path.rsplit("/", 1)[-1])
                if ver in state.existing_hangar_versions:
                    self._send_json(200, {"name": ver})
                else:
                    self._send_json(404, {"message": "not found"})
                return

            self._send_json(404, {"error": f"unhandled GET {path}"})

        def do_POST(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length)

            if path == "/modrinth/version":
                parts = parse_multipart_body(self.headers["Content-Type"], body)
                meta = json.loads(parts["data"][1].decode("utf-8"))
                filename, jar_bytes = parts["_0"]
                state.modrinth_uploads.append(
                    {
                        "auth": self.headers.get("Authorization"),
                        "ua": self.headers.get("User-Agent"),
                        "meta": meta,
                        "filename": filename,
                        "jar_bytes": jar_bytes,
                    }
                )
                self._send_json(200, {"id": "new-mr-ver"})
                return

            if path == "/hangar/authenticate":
                qs = urllib.parse.parse_qs(parsed.query)
                api_key = qs.get("apiKey", [""])[0]
                state.hangar_auth_keys.append(api_key)
                if api_key == "hangar-secret-key":
                    self._send_json(200, {"token": "jwt-token-xyz", "expiresIn": 60000})
                else:
                    self._send_json(401, {"message": "bad api key"})
                return

            if path == "/hangar/projects/deathban-pro/upload":
                if self.headers.get("Authorization") != "HangarAuth jwt-token-xyz":
                    self._send_json(401, {"message": "missing jwt"})
                    return
                parts = parse_multipart_body(self.headers["Content-Type"], body)
                meta = json.loads(parts["versionUpload"][1].decode("utf-8"))
                filename, jar_bytes = parts["files"]
                state.hangar_uploads.append(
                    {
                        "auth": self.headers.get("Authorization"),
                        "meta": meta,
                        "filename": filename,
                        "jar_bytes": jar_bytes,
                    }
                )
                self._send_json(200, {"url": "https://hangar.papermc.io/deathban-pro"})
                return

            self._send_json(404, {"error": f"unhandled POST {path}"})

    return Handler


class PublishRegistriesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.tmp = Path(self.tmpdir.name)
        self.jar = self.tmp / "DeathBanPro-2.1.0-alpha.6.jar"
        self.jar.write_bytes(b"PK\x03\x04fake-jar-payload")
        self.notes = self.tmp / "NOTES.md"
        self.notes.write_text(
            "See [API](docs/API.md) and [site](https://kevintcoughlin.com/deathban-pro/).\n",
            encoding="utf-8",
        )
        self.summary = self.tmp / "summary.md"

        self.state = MockRegistryState()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(self.state))
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.tmpdir.cleanup()

    def _base_env(self, **overrides: str) -> dict[str, str]:
        env = {
            "PLUGIN_JAR": str(self.jar),
            "PLUGIN_VERSION": "2.1.0-alpha.6",
            "IS_PRERELEASE": "1",
            "CHANGELOG_FILE": str(self.notes),
            "MODRINTH_TOKEN": "mrp_secret_token",
            "HANGAR_API_TOKEN": "hangar-secret-key",
            "MODRINTH_API_URL": f"http://127.0.0.1:{self.port}/modrinth",
            "HANGAR_API_URL": f"http://127.0.0.1:{self.port}/hangar",
            "GITHUB_STEP_SUMMARY": str(self.summary),
        }
        env.update(overrides)
        return env

    def test_alpha_prerelease_uploads_to_both_registries(self) -> None:
        rc = publish_registries.run(self._base_env())
        self.assertEqual(rc, 0)

        self.assertEqual(len(self.state.modrinth_uploads), 1)
        mr = self.state.modrinth_uploads[0]
        self.assertEqual(mr["auth"], "mrp_secret_token")
        self.assertEqual(mr["filename"], "DeathBanPro-2.1.0-alpha.6.jar")
        self.assertEqual(mr["jar_bytes"], b"PK\x03\x04fake-jar-payload")
        self.assertEqual(mr["meta"]["project_id"], "MR123456")
        self.assertEqual(mr["meta"]["version_type"], "alpha")
        self.assertEqual(mr["meta"]["game_versions"], ["26.3"])
        self.assertEqual(mr["meta"]["loaders"], ["paper"])
        self.assertEqual(
            mr["meta"]["dependencies"],
            [{"project_id": "lKEzGugV", "dependency_type": "optional"}],
        )
        self.assertIn(
            "https://github.com/KevinTCoughlin/deathban-pro/blob/main/docs/API.md",
            mr["meta"]["changelog"],
        )
        self.assertIn(
            "https://kevintcoughlin.com/deathban-pro/",
            mr["meta"]["changelog"],
        )

        self.assertEqual(len(self.state.hangar_uploads), 1)
        hg = self.state.hangar_uploads[0]
        self.assertEqual(hg["auth"], "HangarAuth jwt-token-xyz")
        self.assertEqual(hg["filename"], "DeathBanPro-2.1.0-alpha.6.jar")
        self.assertEqual(hg["jar_bytes"], b"PK\x03\x04fake-jar-payload")
        self.assertEqual(hg["meta"]["channel"], "Snapshot")
        self.assertEqual(hg["meta"]["platformDependencies"], {"PAPER": ["26.3"]})
        self.assertEqual(
            hg["meta"]["pluginDependencies"]["PAPER"],
            [
                {
                    "name": "PlaceholderAPI",
                    "projectId": 1289,
                    "required": False,
                    "platform": "PAPER",
                    "externalUrl": None,
                }
            ],
        )

        summary_text = self.summary.read_text(encoding="utf-8")
        self.assertIn("published (alpha)", summary_text)
        self.assertIn("published (Snapshot)", summary_text)

    def test_beta_and_custom_hangar_channel(self) -> None:
        rc = publish_registries.run(
            self._base_env(
                PLUGIN_VERSION="2.1.0-beta.1",
                IS_PRERELEASE="1",
                HANGAR_PRERELEASE_CHANNEL="Beta",
            )
        )
        self.assertEqual(rc, 0)
        self.assertEqual(self.state.modrinth_uploads[0]["meta"]["version_type"], "beta")
        self.assertEqual(self.state.hangar_uploads[0]["meta"]["channel"], "Beta")

    def test_stable_release_channel(self) -> None:
        rc = publish_registries.run(
            self._base_env(PLUGIN_VERSION="2.1.0", IS_PRERELEASE="0")
        )
        self.assertEqual(rc, 0)
        self.assertEqual(
            self.state.modrinth_uploads[0]["meta"]["version_type"], "release"
        )
        self.assertEqual(self.state.hangar_uploads[0]["meta"]["channel"], "Release")

    def test_idempotent_skip_when_versions_exist(self) -> None:
        self.state.existing_modrinth_versions.add("2.1.0-alpha.6")
        self.state.existing_hangar_versions.add("2.1.0-alpha.6")
        rc = publish_registries.run(self._base_env())
        self.assertEqual(rc, 0)
        self.assertEqual(len(self.state.modrinth_uploads), 0)
        self.assertEqual(len(self.state.hangar_uploads), 0)
        summary_text = self.summary.read_text(encoding="utf-8")
        self.assertIn("skipped (already exists)", summary_text)

    def test_missing_tokens_optional_vs_required(self) -> None:
        rc_optional = publish_registries.run(
            self._base_env(
                MODRINTH_TOKEN="",
                HANGAR_API_TOKEN="",
                REQUIRE_SECRETS="0",
            )
        )
        self.assertEqual(rc_optional, 0)
        self.assertEqual(len(self.state.modrinth_uploads), 0)
        self.assertEqual(len(self.state.hangar_uploads), 0)

        rc_required = publish_registries.run(
            self._base_env(
                MODRINTH_TOKEN="",
                HANGAR_API_TOKEN="",
                REQUIRE_SECRETS="1",
            )
        )
        self.assertEqual(rc_required, 1)

    def test_rewrite_relative_links_preserves_dotfiles(self) -> None:
        markdown = (
            "See [CI](.github/workflows/ci.yml), "
            "[workflow](./.github/workflows/release.yml), "
            "[dotfile](.editorconfig), and [guide](./docs/API.md).\n"
        )
        rewritten = publish_registries.rewrite_relative_links(
            markdown, "KevinTCoughlin/deathban-pro"
        )
        self.assertEqual(
            rewritten,
            "See [CI](https://github.com/KevinTCoughlin/deathban-pro/blob/main/.github/workflows/ci.yml), "
            "[workflow](https://github.com/KevinTCoughlin/deathban-pro/blob/main/.github/workflows/release.yml), "
            "[dotfile](https://github.com/KevinTCoughlin/deathban-pro/blob/main/.editorconfig), "
            "and [guide](https://github.com/KevinTCoughlin/deathban-pro/blob/main/docs/API.md).\n",
        )

    def test_rewrite_relative_links_preserves_mixed_case_schemes(self) -> None:
        markdown = (
            "See [HTTPS](HTTPS://example.com/docs), "
            "[Http](Http://example.com), "
            "[mail](MAILTO:ops@example.com), "
            "and [guide](docs/API.md).\n"
        )
        rewritten = publish_registries.rewrite_relative_links(
            markdown, "KevinTCoughlin/deathban-pro"
        )
        self.assertEqual(
            rewritten,
            "See [HTTPS](HTTPS://example.com/docs), "
            "[Http](Http://example.com), "
            "[mail](MAILTO:ops@example.com), "
            "and [guide](https://github.com/KevinTCoughlin/deathban-pro/blob/main/docs/API.md).\n",
        )


if __name__ == "__main__":
    unittest.main()
