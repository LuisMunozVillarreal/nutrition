"""Tests for the CircleCI flux preview generation script."""

import json
import re
import subprocess
import sys
from pathlib import Path

import pytest
import yaml
from click.testing import CliRunner
from generate_flux_preview import _build_preview_rbac, generate_manifest, main
from sanitise_branch import MAX_LENGTH, sanitise_branch_name


@pytest.fixture
def mock_check_output(mocker):
    """Fixture to mock subprocess.check_output."""
    return mocker.patch("generate_flux_preview.subprocess.check_output")


@pytest.fixture
def mock_run(mocker):
    """Fixture to mock subprocess.run."""
    return mocker.patch("generate_flux_preview.subprocess.run")


def test_sanitize_branch():
    """Test branch sanitization is deterministic and collision-resistant."""
    branches = [
        "feature/new-ui",
        "feature/new/ui",
        "feature/new_ui",
        "JIRA_123",
        "feature/foo",
        "feature-foo",
        "feature+foo",
        "feature@foo",
        "",
        "___",
        "a" * 34,
        "a" * 35,
    ]

    for branch_input in branches:
        result = sanitise_branch_name(branch_input)
        assert result == sanitise_branch_name(branch_input)
        assert len(result) <= MAX_LENGTH
        assert result[0].isalnum() and result[-1].isalnum()
        assert (
            re.fullmatch(r"[a-z0-9]([-a-z0-9]*[a-z0-9])?", result) is not None
        )


def test_sanitize_branch_is_case_resilient():
    """Test valid branch-case variants produce distinct outputs."""
    assert sanitise_branch_name("feature/Case-Branch") != sanitise_branch_name(
        "feature/case-branch"
    )


def test_sanitize_has_stable_hash_collision_resistance():
    """Regression test for collisions that normalize to the same slug."""
    slug_a = sanitise_branch_name("feature/foo")
    slug_b = sanitise_branch_name("feature-foo")
    slug_c = sanitise_branch_name("feature@foo")
    slug_d = sanitise_branch_name("feature+foo")

    assert slug_a != slug_b
    assert slug_a != slug_c
    assert slug_b != slug_c
    assert slug_c != slug_d


def test_sanitize_deterministic_collision_matrix():
    """Regression tests for deterministic output across collision-sensitive inputs."""
    candidate_branches = [
        "feature/foo",
        "feature-foo",
        "feature+foo",
        "feature@foo",
        "Feature/Foo",
        "feature/foo/",
        "_",
        "",
        "a" * 34,
        "a" * 35,
    ]

    sanitized = [sanitise_branch_name(branch) for branch in candidate_branches]
    assert len(sanitized) == len(set(sanitized))
    assert all(
        len(name) <= MAX_LENGTH
        and re.fullmatch(r"[a-z0-9]([-a-z0-9]*[a-z0-9])?", name)
        for name in sanitized
    )


def test_build_preview_rbac_is_namespace_scoped():
    """Preview RBAC must be namespace-scoped and never cluster-scoped."""
    sanitized = sanitise_branch_name("feature/test")
    namespace = f"nutrition-staging--{sanitized}"
    rbac_manifest = _build_preview_rbac(namespace, sanitized)

    assert "kind: ClusterRole" not in rbac_manifest
    assert "kind: ClusterRoleBinding" not in rbac_manifest
    assert "namespace: flux-system" in rbac_manifest
    assert f"namespace: {namespace}" in rbac_manifest
    assert f"name: nutrition-preview-rbac-{sanitized}" in rbac_manifest
    assert f"name: nutrition-preview-sa-{sanitized}" in rbac_manifest
    assert f"name: nutrition-preview-sa-{sanitized}" in rbac_manifest


def test_generate_manifest_content():
    """Test manifest generation with custom domain."""
    branch = "feature/test"
    image_tag = "v1.0.0"
    preview_domain = "custom.example.com"

    manifest, sanitized = generate_manifest(branch, image_tag, preview_domain)

    assert sanitized == sanitise_branch_name(branch)
    assert f"name: nutrition-preview-{sanitized}" in manifest
    assert f"targetNamespace: nutrition-staging--{sanitized}" in manifest
    assert f"serviceAccountName: nutrition-preview-sa-{sanitized}" in manifest
    assert f"name: source-{sanitized}" in manifest
    assert "name: SKIP_DB_RESTORE" not in manifest
    assert "initContainers:" in manifest
    assert manifest.count("name: REPAIR_USERLESS_PREVIEW_DB") == 1
    assert 'value: "https://custom.example.com"' in manifest
    assert yaml.safe_load(manifest)["spec"]["images"][0]["newTag"] == image_tag
    assert "value: custom.example.com" in manifest
    assert "name: HEALTH_SYNC_TOKEN_PEPPER" in manifest
    assert "name: HEALTH_SYNC_TRUSTED_PROXY_COUNT" in manifest
    assert "name: HEALTH_SYNC_TRUSTED_PROXY_CIDRS" in manifest
    assert "path: /spec/rules/0/http/paths/-" not in manifest
    # Traefik registers the middleware as {namespace}-health-sync-body-limit
    # (double dash collapsed to single), so the ingress annotation must match.
    assert (
        f"value: nutrition-staging-{sanitized}-health-sync-body-limit"
        "@kubernetescrd" in manifest
    )
    assert (
        "target:\n        kind: Ingress\n        name: nutrition-health-sync"
        in manifest
    )
    assert "path: /api/health-sync" not in manifest

    repository = Path(__file__).resolve().parents[2]
    services = [
        document
        for document in yaml.safe_load_all(
            (repository / "platform/k8s/base/backend.yaml").read_text()
        )
        if document and document.get("kind") == "Service"
    ]
    backend_service = next(
        service
        for service in services
        if service["metadata"]["name"] == "nutrition-backend"
    )
    assert 80 in {port["port"] for port in backend_service["spec"]["ports"]}


def test_preview_restore_repairs_a_migrated_database_without_users():
    """Dynamic previews recover when stale credentials left only the schema."""
    manifest, _ = generate_manifest("feature/test", "v1", "custom.example.com")

    assert "name: REPAIR_USERLESS_PREVIEW_DB" in manifest
    assert 'value: "true"' in manifest

    repository = Path(__file__).resolve().parents[2]
    restore_patch = (
        repository / "platform/k8s/overlays/staging/db-restore-patch.yaml"
    ).read_text()
    assert "REPAIR_USERLESS_PREVIEW_DB" in restore_patch
    assert "get_user_model().objects.exists()" in restore_patch
    assert "DB has no users. Restoring from backup" in restore_patch


def test_generate_manifest_default_domain():
    """Test manifest generation with default domain placeholder."""
    branch = "flux"
    image_tag = "latest"
    preview_domain = None

    manifest, _ = generate_manifest(branch, image_tag, preview_domain)

    sanitized = sanitise_branch_name(branch)
    assert f"staging--{sanitized}.${{BASE_DOMAIN}}" in manifest


def test_main_execution(mock_check_output, mock_run):
    """Test the main function with full execution."""
    mock_check_output.return_value = b"https://github.com/user/repo"
    runner = CliRunner()

    result = runner.invoke(main, ["feature/test", "v1"])

    sanitized = sanitise_branch_name("feature/test")

    assert result.exit_code == 0
    assert (
        "Applying Flux resources for branch 'feature/test' to cluster (preview"
        in result.output
    )
    assert (
        f"Successfully applied namespace, service account, "
        f"GitRepository 'source-{sanitized}' and Kustomization "
        f"'nutrition-preview-{sanitized}' as "
        f"'nutrition-preview-sa-{sanitized}'."
    ) in result.output
    mock_check_output.assert_not_called()
    mock_run.assert_called_once()


def test_main_dry_run(mock_check_output):
    """Test the main function dry-run mode."""
    mock_check_output.return_value = b"git@github.com:user/repo.git"
    runner = CliRunner()

    result = runner.invoke(main, ["feature/test", "v1", "--dry-run"])
    sanitized = sanitise_branch_name("feature/test")

    assert result.exit_code == 0
    assert (
        "--- Dry Run: Applying the following to cluster ---" in result.output
    )
    assert (
        "url: ssh://git@github.com/LuisMunozVillarreal/nutrition"
        in result.output
    )
    assert (
        f"serviceAccountName: nutrition-preview-sa-{sanitized}"
        in result.output
    )
    assert "SKIP_DB_RESTORE" not in result.output
    assert "kind: ServiceAccount" in result.output
    assert "kind: Role" in result.output
    assert "kind: RoleBinding" in result.output
    assert 'branch: "feature/test"' in result.output
    documents = list(yaml.safe_load_all(result.output.split("\n", 1)[1]))
    source = next(doc for doc in documents if doc["kind"] == "GitRepository")
    assert source["spec"]["secretRef"]["name"] == "nutrition-git"


def test_non_bmp_branch_round_trips_through_yaml():
    """YAML must preserve non-BMP characters without surrogate escapes."""
    branch = "feature/🚀"
    result = CliRunner().invoke(main, [branch, "v1", "--dry-run"])
    assert result.exit_code == 0
    docs = yaml.safe_load_all(result.output.split("\n", 1)[1])
    source = next(doc for doc in docs if doc["kind"] == "GitRepository")
    assert source["spec"]["ref"]["branch"] == branch


def test_git_repository_tracks_the_pr_branch_not_main(mock_check_output):
    """Previews must render the PR's own k8s manifests, not main's.
    If the GitRepository tracks main, PR-only ingresses (for example the
    Health Sync route) never reach the preview and end-to-end preview testing
    silently 404s against the webapp catch-all.
    """
    mock_check_output.return_value = b"https://github.com/user/repo"
    runner = CliRunner()

    result = runner.invoke(
        main, ["feat/samsung-health-steps", "v1", "--dry-run"]
    )

    assert result.exit_code == 0
    assert 'branch: "feat/samsung-health-steps"' in result.output


def test_preview_uses_the_stable_ssh_source_for_an_https_checkout(
    mock_check_output,
):
    """The checkout transport must not determine where Flux sends its credential."""
    # Given an HTTPS checkout and the operator-provisioned stable SSH source
    mock_check_output.return_value = b"https://example.com/test/repo"
    repository = Path(__file__).resolve().parents[2]
    stable = yaml.safe_load(
        (repository / "platform/flux/source.yaml").read_text()
    )
    # When generating the resources for the branch
    result = CliRunner().invoke(main, ["feature/test", "v1", "--dry-run"])
    docs = yaml.safe_load_all(result.output.split("\n", 1)[1])
    preview = next(doc for doc in docs if doc["kind"] == "GitRepository")
    # Then the credential and its SSH destination match the stable source
    assert preview["spec"]["url"] == stable["spec"]["url"]
    assert preview["spec"]["secretRef"] == stable["spec"]["secretRef"]


def test_main_skip_main_branch():
    """Test that main branch is skipped."""
    runner = CliRunner()

    result = runner.invoke(main, ["main", "v1"])

    assert result.exit_code == 0
    assert (
        "Branch is main. Skipping preview generation (handled by prod flow)."
        in result.output
    )


def test_main_subprocess_error(mock_check_output, mock_run):
    """Test error handling during kubectl apply."""
    mock_check_output.return_value = b"https://github.com/user/repo"
    mock_run.side_effect = subprocess.CalledProcessError(1, "kubectl")
    runner = CliRunner()

    result = runner.invoke(main, ["feature/fail", "v1"])

    assert result.exit_code == 1
    assert "Failed to apply manifests" in result.output


@pytest.mark.parametrize(
    "case",
    [
        "current",
        "eventual",
        "old-condition",
        "old-status",
        "not-ready",
        "wrong-branch",
        "old-revision",
        "backend",
        "db-restore",
        "webapp",
        "api-error",
        "rollout-error",
        "superseded",
    ],
)
def test_preview_wait_requires_current_rollout(tmp_path, case):
    """Run the CI wait against offline Flux and Deployment snapshots."""
    root = Path(__file__).resolve().parents[2]
    config = yaml.safe_load((root / ".circleci/config.yml").read_text())
    command = config["jobs"]["deploy-preview"]["steps"][-1]["run"]["command"]
    branch, sha = "feature/preview", "a" * 40
    revision = "other" if case == "wrong-branch" else branch
    tag = "b" * 40 if case == "old-revision" else sha
    flux = {
        "metadata": {"generation": 2},
        "spec": {},
        "status": {
            "observedGeneration": 1 if case == "old-status" else 2,
            "lastAppliedRevision": f"{revision}@sha1:{tag}",
            "conditions": [
                {
                    "type": "Ready",
                    "status": "False" if case == "not-ready" else "True",
                    "observedGeneration": 1 if case == "old-condition" else 2,
                }
            ],
        },
    }

    def deployment(component):
        def container(name):
            image_tag = "b" * 40 if case == name else sha
            image = f"luismunozvillarreal/nutrition-{component}:{image_tag}"
            return {"name": name, "image": image}

        pod = {"containers": [container(component)]}
        if component == "backend":
            pod["initContainers"] = [container("db-restore")]
        return json.dumps({"spec": {"template": {"spec": pod}}})

    calls = tmp_path / "calls"
    (tmp_path / "python3").symlink_to(sys.executable)
    kubectl = tmp_path / "kubectl"
    kubectl.write_text("""#!/bin/bash
case "$1 $2" in
  'annotate kustomization') ;;
  'get kustomization')
    [[ $CASE != api-error ]] || exit 1
    if [[ $CASE == superseded && -s $CALLS || $CASE == eventual && ! $RETRIED ]]; then
      FLUX=${FLUX/$CIRCLE_SHA1/old}
    fi
    if [[ $* == *jsonpath* ]]; then echo True; else echo "$FLUX"; fi ;;
  'get deployment')
    case $3 in
      nutrition-backend) echo "$BACKEND" ;;
      nutrition-webapp) echo "$WEBAPP" ;;
    esac ;;
  'rollout status')
    echo "$3" >> "$CALLS"
    [[ $CASE != rollout-error ]] ;;
esac
""")
    kubectl.chmod(0o700)
    clock = """
now=0
date() { echo "$now"; }
sleep() { export RETRIED=1; now=$((now + 301)); }
"""
    result = subprocess.run(
        ["/bin/bash", "-eo", "pipefail", "-c", clock + command],
        cwd=root,
        env={
            "PATH": str(tmp_path),
            "CIRCLE_BRANCH": branch,
            "CIRCLE_SHA1": sha,
            "CALLS": str(calls),
            "CASE": case,
            "FLUX": json.dumps(flux),
            "BACKEND": deployment("backend"),
            "WEBAPP": deployment("webapp"),
        },
        capture_output=True,
        timeout=5,
        check=False,
    )
    if case in ("current", "eventual"):
        assert result.returncode == 0, result.stderr
        if case == "eventual":
            assert b"Waiting for the current preview" in result.stdout
        assert calls.read_text().splitlines() == [
            "deployment/nutrition-backend",
            "deployment/nutrition-webapp",
        ]
    else:
        assert result.returncode != 0
