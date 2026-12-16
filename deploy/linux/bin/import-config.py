#!/usr/bin/env python3
"""Import the explicit plaintext handoff configuration through the local admin API."""
from __future__ import annotations

import argparse
import hashlib
import http.cookiejar
import json
from pathlib import Path
import sys
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(Path(__file__).resolve().parent))
from setup import PORTABLE_PROVIDER_FILE, read_json, write_json  # noqa: E402


class ImportFailure(RuntimeError):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, file, code, message, headers, target):
        return None


class Admin:
    def __init__(self, runtime: dict):
        self.base = "http://127.0.0.1:" + str(runtime["app"]["adminPort"]) + "/api/admin/v1"
        self.origin = "http://127.0.0.1:" + str(runtime["app"]["adminWebPort"])
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}),
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()), NoRedirect())

    def call(self, path: str, body=None, method=None, key=None):
        if not path.startswith("/") or path.startswith("//"):
            raise ImportFailure("Invalid local administrative path")
        headers = {"Origin": self.origin, "Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        if key:
            headers["Idempotency-Key"] = key
        request = urllib.request.Request(self.base + path, data=data, headers=headers,
                                         method=method or ("POST" if data is not None else "GET"))
        try:
            with self.http.open(request, timeout=35) as response:
                content = response.read(8 * 1024 * 1024 + 1)
                if len(content) > 8 * 1024 * 1024:
                    raise ImportFailure("Administrative response exceeds import bounds")
                return json.loads(content) if content else None
        except urllib.error.HTTPError as error:
            # Bodies may echo submitted configuration. Never forward them to stdout or exceptions.
            raise ImportFailure("Local administrative request failed (HTTP " + str(error.code) + ")") from None
        except (urllib.error.URLError, ValueError, TimeoutError):
            raise ImportFailure("The local administrative API is unavailable or returned invalid data") from None

    def login(self, account: dict) -> None:
        self.call("/auth/login", {"email": account["email"], "password": account["password"]})

    def logout(self) -> None:
        try:
            self.call("/auth/logout", {})
        except ImportFailure:
            pass


def specs_match(expected: dict, actual: dict) -> bool:
    ratio = actual.get("ratio") or (actual.get("specs", {}).get("ratios") or [None])[0]
    if ratio != expected.get("ratio"):
        return False
    for field in ("imageSpecs", "videoSpecs"):
        left, right = expected.get(field), actual.get(field)
        if (left is None) != (right is None):
            return False
        if left is not None:
            if len(left) != len(right):
                return False
            for item in left:
                if not any(all(item.get(key) == row.get(key) for key in ("quality", "duration", "supported", "enabled", "points")) for row in right):
                    return False
    if expected.get("imageSpecs") or expected.get("videoSpecs"):
        return True
    specs = actual.get("specs", {})
    return ((specs.get("qualities") or [None])[0] == expected.get("quality")
            and (expected.get("duration") is None or (specs.get("durations") or [None])[0] == expected.get("duration")))


def import_providers(admin: Admin, publisher: Admin, providers: list) -> None:
    reason = "Linux 原生测试交付配置导入"
    for definition in providers:
        desired_enabled = definition["enabled"]
        settings = {key: definition[key] for key in ("name", "apiMode", "baseUrl", "chatPath", "modelsPath") if key in definition}
        settings.update(enabled=desired_enabled, reason=reason)
        all_providers = admin.call("/ai/providers")
        matching = [row for row in all_providers if row["name"] == definition["name"]
                    and row["apiMode"] == definition["apiMode"]
                    and row["baseUrl"].rstrip("/") == definition["baseUrl"].rstrip("/")
                    and (not definition.get("chatPath") or row.get("chatPath") == definition["chatPath"])
                    and (not definition.get("modelsPath") or row.get("modelsPath") == definition["modelsPath"])]
        if len(matching) > 1:
            raise ImportFailure("Multiple matching local providers exist; existing configuration was preserved")
        provider = matching[0] if matching else None
        if provider is None:
            settings["enabled"] = desired_enabled or bool(definition["models"])
            provider = admin.call("/ai/providers", settings)
        if definition.get("apiKey") and not provider.get("keyConfigured"):
            provider = admin.call("/ai/providers/" + provider["id"] + "/credential",
                {"apiKey": definition["apiKey"], "version": provider["version"], "reason": reason})
        catalog = admin.call("/model-catalog")
        used = set()
        for model in definition["models"]:
            mode = model.get("mode") or "HIGH_SPEED"
            priority = model.get("priority", 100)
            desired_status = model["status"]
            compatible = [row for row in catalog if row["id"] not in used
                          and row.get("providerAlias") == provider["alias"]
                          and all(row.get(field) == model.get(field) for field in ("name", "providerModel", "type", "tier", "cost"))
                          and row.get("mode") == mode and row.get("priority") == priority
                          and bool(row.get("imageInput")) == bool(model.get("imageInput"))
                          and specs_match(model, row)]
            revision = next((row for row in compatible if row["status"] == desired_status), None)
            revision = revision or next((row for row in compatible if row["status"] == "DRAFT"), None)
            if revision is None:
                if not provider["enabled"]:
                    provider = admin.call("/ai/providers/" + provider["id"] + "/update",
                        {**settings, "enabled": True, "version": provider["version"]})
                body = {"providerConnectionId": provider["id"], "mode": mode, "reason": reason}
                for field in ("name", "providerModel", "type", "tier", "cost", "ratio", "quality", "duration", "priority",
                              "imageInput", "imageSpecs", "videoSpecs", "videoDefaults"):
                    if model.get(field) is not None:
                        body[field] = model[field]
                revision = admin.call("/model-revisions", body)
            used.add(revision["id"])
            if desired_status == "PUBLISHED" and revision["status"] != "PUBLISHED":
                publisher.call("/model-revisions/" + revision["id"] + "/publish", {"reason": reason})
            elif desired_status == "SUSPENDED" and revision["status"] != "SUSPENDED":
                admin.call("/model-revisions/" + revision["id"] + "/suspend", {"reason": reason})
        if provider["enabled"] != desired_enabled:
            admin.call("/ai/providers/" + provider["id"] + "/update",
                {**settings, "enabled": desired_enabled, "version": provider["version"]})


def voice_provider(catalog: dict, identity: str) -> dict:
    provider = next((row for row in catalog.get("providers", []) if row["id"] == identity), None)
    if not provider or not provider.get("implemented") or provider.get("version") is None:
        raise ImportFailure("An exported voice provider is unsupported by this backend")
    return provider


def import_voice(admin: Admin, voice: dict | None) -> None:
    if not voice:
        return
    reason = "Linux 原生测试交付语音配置导入"
    catalog = admin.call("/voice-providers")
    for definition in voice["providers"]:
        identity = definition["id"]
        provider = voice_provider(catalog, identity)
        if definition.get("apiKey") and not provider.get("configured"):
            catalog = admin.call("/voice-providers/" + identity,
                {"version": provider["version"], "apiKey": definition["apiKey"], "workspaceId": definition.get("workspaceId"), "reason": reason}, method="PUT")
            provider = voice_provider(catalog, identity)
        def draft(points):
            nonlocal catalog, provider
            catalog = admin.call("/voice-providers/" + identity + "/price-draft",
                {"expectedPublishedRevision": provider["publishedPrice"]["revision"],
                 "expectedDraftRevision": provider["draftPrice"]["revision"], "points": points}, method="PUT")
            provider = voice_provider(catalog, identity)
        published = definition.get("publishedPoints")
        if published is not None and provider["publishedPrice"].get("points") != published:
            if provider["draftPrice"].get("points") != published:
                draft(published)
            catalog = admin.call("/voice-providers/" + identity + "/price-publish",
                {"expectedPublishedRevision": provider["publishedPrice"]["revision"],
                 "expectedDraftRevision": provider["draftPrice"]["revision"], "reason": reason})
            provider = voice_provider(catalog, identity)
        desired_draft = definition.get("draftPoints")
        if desired_draft is not None and provider["draftPrice"].get("points") != desired_draft:
            draft(desired_draft)
        if provider["enabled"] != definition["enabled"]:
            catalog = admin.call("/voice-providers/" + identity + "/availability",
                {"version": provider["version"], "enabled": definition["enabled"], "reason": reason}, method="PUT")
    if voice.get("activeId") and catalog.get("activeId") != voice["activeId"]:
        provider = voice_provider(catalog, voice["activeId"])
        admin.call("/voice-providers/" + provider["id"] + "/activate", {"version": provider["version"], "reason": reason})
    elif voice.get("managedRouting") and not voice.get("activeId"):
        configured = next((row for row in voice["providers"] if row.get("apiKey") and row.get("publishedPoints") is not None), None)
        if configured:
            provider = voice_provider(catalog, configured["id"])
            catalog = admin.call("/voice-providers/" + provider["id"] + "/activate", {"version": provider["version"], "reason": reason})
            provider = voice_provider(catalog, configured["id"])
            admin.call("/voice-providers/" + provider["id"] + "/availability",
                {"version": provider["version"], "enabled": False, "reason": reason}, method="PUT")


def import_access(admin: Admin, policies: list) -> None:
    if not policies:
        return
    current = admin.call("/model-access-policies")
    for policy in policies:
        if policy.get("subjectType") == "USER":
            # Source machine account identities are not part of the application package.
            continue
        fields = ("name", "subjectType", "subject", "tier", "effect")
        existing = next((row for row in current if all(row.get(field) == policy.get(field) for field in fields)), None)
        if existing:
            continue
        if not policy.get("enabled", True):
            # A disabled source-only policy grants no access and does not need a new active rule.
            continue
        admin.call("/model-access-policies", {**{field: policy[field] for field in fields}, "reason": "Linux 交付包模型访问策略"})


def validate_payload(payload: dict) -> None:
    if payload.get("version") not in (2, 3) or not isinstance(payload.get("providers"), list) or not payload["providers"]:
        raise ImportFailure("Unsupported portable configuration")
    for provider in payload["providers"]:
        if not isinstance(provider.get("enabled"), bool) or not isinstance(provider.get("models"), list):
            raise ImportFailure("Invalid portable provider definition")
        if provider["models"] and not provider.get("apiKey"):
            raise ImportFailure("Model definitions have no saved provider credential")
        if any(model.get("status") not in ("DRAFT", "PUBLISHED", "SUSPENDED") for model in provider["models"]):
            raise ImportFailure("Invalid exported publication state")


def import_configuration(root: Path) -> None:
    root = root.resolve()
    runtime = read_json(root / "state/runtime.json")
    package_path = root / PORTABLE_PROVIDER_FILE
    digest = hashlib.sha256(package_path.read_bytes()).hexdigest() if package_path.is_file() else None
    completed_path = root / "state/config-imported.json"
    if completed_path.exists():
        completed = read_json(completed_path)
        if completed.get("ownerId") != runtime["ownerId"] or (digest and completed.get("packageSha256") != digest):
            raise ImportFailure("This state belongs to another configuration package; extract into a fresh directory")
        print("Portable API configuration is already imported; existing accounts and settings were reused")
        return
    if not digest:
        raise ImportFailure("The first launch requires test-config/providers.json")
    state_path = root / "state/import-state.json"
    state = read_json(state_path) if state_path.exists() else {
        "version": 1, "ownerId": runtime["ownerId"], "packageSha256": digest,
        "walletGrantKey": str(uuid.uuid4()), "freeWalletGrantKey": str(uuid.uuid4())}
    if state.get("ownerId") != runtime["ownerId"] or state.get("packageSha256") != digest:
        raise ImportFailure("Partial import belongs to a different configuration package")
    write_json(state_path, state)
    accounts = read_json(root / "state/accounts.json")
    payload = read_json(package_path)
    validate_payload(payload)
    admin, publisher = Admin(runtime), Admin(runtime)
    try:
        admin.login(accounts["admin"])
        publisher.login(accounts["publisher"])
        import_providers(admin, publisher, payload["providers"])
        import_voice(admin, payload.get("voice"))
        import_access(admin, payload.get("accessPolicies", []))
        plan = payload.get("testPlan") or "FREE"
        if plan not in ("FREE", "BASIC", "PRO", "FLAGSHIP"):
            raise ImportFailure("Invalid test membership plan")
        admin.call("/wallet-adjustments", {"email": accounts["user"]["email"], "credits": 20,
            "plan": plan, "reason": "Linux 测试交付初始余额"}, key=state["walletGrantKey"])
        admin.call("/wallet-adjustments", {"email": accounts["free"]["email"], "credits": 20,
            "reason": "Linux 免费测试用户初始余额"}, key=state["freeWalletGrantKey"])
        write_json(completed_path, {"version": 1, "ownerId": runtime["ownerId"], "packageSha256": digest})
        print("Portable API/model/voice configuration imported successfully; no paid generation was submitted")
    finally:
        admin.logout()
        publisher.logout()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    arguments = parser.parse_args()
    try:
        import_configuration(arguments.root)
    except (ImportFailure, OSError, ValueError, KeyError) as error:
        if isinstance(error, ImportFailure):
            print("Configuration import failed: " + str(error), file=sys.stderr)
        else:
            print("Configuration import failed; existing passwords were preserved. Correct the local configuration and retry.", file=sys.stderr)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
