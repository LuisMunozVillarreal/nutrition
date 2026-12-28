#!/usr/bin/env python3
"""Operator-only fresh installation; never called by deployment CI.

Keep all app parents and CI suspended throughout create and seed. SHA tags must
be approved, already-published commit images, never mutable aliases. This helper
does not establish image provenance or validate private runtime prerequisites.
"""

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

import yaml

APPS = ("nutrition-production", "nutrition-staging")
RESOURCE = "kustomizations.kustomize.toolkit.fluxcd.io"
MARKER = "nutrition-bootstrap"
# Flux retains this manager during SSA adoption; default kubectl managers lose
# omitted fields, including the suspension that prevents a premature rollout.
FIELD_MANAGER = "flux-client-side-apply"


class BootstrapError(Exception):
    """A safe diagnostic that contains no private resource values."""


def kubectl(context, *args, body=None):
    """Capture API output and suppress raw diagnostics and endpoint addresses."""
    try:
        result = subprocess.run(
            ["kubectl", "--context", context, *args],
            input=body,
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        raise BootstrapError(
            "kubectl failed; inspect privately before retrying."
        ) from None
    if result.returncode:
        raise BootstrapError(
            "kubectl failed; inspect privately before retrying."
        )
    return result.stdout


def read_apps(context):
    """Read both fixed targets; API errors must not be mistaken for absence."""
    return [
        json.loads(output) if output.strip() else None
        for name in APPS
        for output in [
            kubectl(
                context,
                "get",
                RESOURCE,
                name,
                "-n",
                "flux-system",
                "--ignore-not-found",
                "-o",
                "json",
                "--request-timeout=30s",
            )
        ]
    ]


def validate_child(name, resource, images=None, suspended=True):
    """Check identity, source, bootstrap marker and the expected safety fields."""
    if not resource:
        raise BootstrapError("Both bootstrap children must exist.")
    meta, spec = resource["metadata"], resource["spec"]
    environment = name.removeprefix("nutrition-")
    if (
        meta.get("deletionTimestamp")
        or meta["name"] != name
        or meta["namespace"] != "flux-system"
        or meta.get("annotations", {}).get(MARKER) != "suspended-images-v1"
        or spec.get("suspend") is not suspended
        or spec.get("sourceRef")
        != {"kind": "GitRepository", "name": "nutrition"}
        or spec.get("path") != f"./platform/k8s/overlays/{environment}"
        or spec.get("targetNamespace") != name
    ):
        raise BootstrapError(
            "Child is not in the expected fresh-install state."
        )
    if images is not None and spec.get("images") != images:
        raise BootstrapError(
            "Both approved image overrides must match before proceeding."
        )


def validate(resources, images=None, suspended=True):
    """Validate all targets before a write and again on API readback."""
    for name, resource in zip(APPS, resources, strict=True):
        validate_child(name, resource, images, suspended)


def create(context, completed_uid=None):
    """Create only absent children, suspended from their very first API write."""
    resources = read_apps(context)
    existing = [r for r in resources if r is not None]
    if completed_uid is not None:
        if (
            not completed_uid
            or len(existing) != 1
            or existing[0]["metadata"]["uid"] != completed_uid
            or "images" in existing[0]["spec"]
        ):
            raise BootstrapError("Not a partial fresh create checkpoint.")
    elif existing:
        raise BootstrapError("Create never adopts an existing installation.")
    manifest = Path(__file__).parent / "flux/apps/applications.yaml"
    children = list(yaml.safe_load_all(manifest.read_text()))
    for child in children:
        child["metadata"].setdefault("annotations", {})[
            MARKER
        ] = "suspended-images-v1"
        child["spec"]["suspend"] = True
    validate(children)
    missing = []
    for child, current in zip(children, resources, strict=True):
        if current is None:
            missing.append(child)
        else:
            validate_child(child["metadata"]["name"], current)
    kubectl(
        context,
        "create",
        f"--field-manager={FIELD_MANAGER}",
        "-f",
        "-",
        "--request-timeout=30s",
        body=json.dumps(
            {"apiVersion": "v1", "kind": "List", "items": missing}
        ),
    )
    after = read_apps(context)
    validate(after)
    if any("images" in child["spec"] for child in after):
        raise BootstrapError("Unexpected images during create.")
    if completed_uid and not any(
        r["metadata"]["uid"] == completed_uid for r in after
    ):
        raise BootstrapError("Surviving child changed during recovery.")


def change(context, action, images, expected_uids, completed_uid=None):
    """Seed while suspended or explicitly resume after checking both children."""
    resources = read_apps(context)
    if (
        not expected_uids
        or not all(expected_uids)
        or len(set(expected_uids)) != len(APPS)
        or [r["metadata"]["uid"] for r in resources if r]
        != list(expected_uids)
    ):
        raise BootstrapError("Both original child UIDs must match.")
    pending = []
    if completed_uid is not None and (
        action != "resume"
        or not resources[0]
        or resources[0]["metadata"]["uid"] != completed_uid
    ):
        raise BootstrapError("Not a partial resume checkpoint.")
    for name, resource in zip(APPS, resources, strict=True):
        completed = (
            completed_uid is not None
            and resource is not None
            and resource["metadata"]["uid"] == completed_uid
        )
        validate_child(
            name,
            resource,
            images if action == "resume" else None,
            suspended=not completed,
        )
        if action == "seed" and "images" in resource["spec"]:
            if resource["spec"]["images"] != images:
                raise BootstrapError(
                    "Seeded images differ from the approved pair."
                )
            continue
        if not completed:
            pending.append(resource)
    for resource in pending:
        # Compare-and-swap guards prevent resuming or seeding changed resources.
        operations = [
            {
                "op": "test",
                "path": "/metadata/resourceVersion",
                "value": resource["metadata"]["resourceVersion"],
            },
            {"op": "test", "path": "/spec", "value": resource["spec"]},
            (
                {"op": "add", "path": "/spec/images", "value": images}
                if action == "seed"
                else {"op": "replace", "path": "/spec/suspend", "value": False}
            ),
        ]
        kubectl(
            context,
            "patch",
            RESOURCE,
            resource["metadata"]["name"],
            "-n",
            "flux-system",
            "--type=json",
            f"--field-manager={FIELD_MANAGER}",
            "-p",
            json.dumps(operations),
            "--request-timeout=30s",
        )
    after = read_apps(context)
    validate(after, images, suspended=action == "seed")
    if [r["metadata"]["uid"] for r in after] != [
        r["metadata"]["uid"] for r in resources
    ]:
        raise BootstrapError("Child replaced during bootstrap.")


def main(argv=None):
    """Require explicit context, approved SHA tags and a separate resume action."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("create", "seed", "resume"))
    parser.add_argument("--context", required=True)
    parser.add_argument(
        "--expected-uids",
        nargs=2,
        metavar=("PRODUCTION", "STAGING"),
        help="original child UIDs from create, required for seed and resume",
    )
    parser.add_argument(
        "--completed-uid", help="confirmed UID after partial create or resume"
    )
    parser.add_argument("--backend-sha")
    parser.add_argument("--webapp-sha")
    args = parser.parse_args(argv)
    if not args.context.strip():
        parser.error("an explicit nonempty context is required")
    if args.action != "create" and not all(
        re.fullmatch(r"[0-9a-f]{40}", value or "")
        for value in (args.backend_sha, args.webapp_sha)
    ):
        parser.error(
            "seed and resume require two approved full lowercase commit SHA tags"
        )
    images = [
        {"name": f"luismunozvillarreal/nutrition-{component}", "newTag": sha}
        for component, sha in (
            ("backend", args.backend_sha),
            ("webapp", args.webapp_sha),
        )
    ]
    try:
        if args.action == "create":
            create(args.context, args.completed_uid)
        else:
            change(
                args.context,
                args.action,
                images,
                args.expected_uids,
                args.completed_uid,
            )
    except (
        BootstrapError,
        ValueError,
        KeyError,
        TypeError,
        OSError,
        yaml.YAMLError,
    ):
        print(
            "Bootstrap stopped; inspect state privately. Do not resume unverified children.",
            file=sys.stderr,
        )
        return 1
    print(f"Bootstrap {args.action} verified for both children.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
