"""Offline contracts for the app-only Flux installation."""

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]


class GitOpsContracts(unittest.TestCase):
    """Cluster ownership must not leak back into the application repo."""

    def test_deploy_jobs_do_not_require_an_out_of_band_ssh_key(self):
        # Given Flux (not the deploy jobs) fetches the app repository via SSH
        config = yaml.safe_load((ROOT / ".circleci/config.yml").read_text())
        for job in ("deploy-production", "deploy-staging", "deploy-preview"):
            with self.subTest(job=job):
                # When inspecting the deployment steps after checkout,
                # then no historical extra SSH key is required on a fresh CI setup.
                self.assertFalse(
                    any(
                        isinstance(step, dict) and "add_ssh_keys" in step
                        for step in config["jobs"][job]["steps"]
                    )
                )

    def test_independent_source_and_ci_owned_images(self):
        """Render a complete standalone installation with stable CI targets."""
        entry = ROOT / "platform/flux"
        self.assertTrue(entry.is_dir(), "app-only Flux entry point is missing")
        output = subprocess.check_output(
            ["kubectl", "kustomize", str(entry)], text=True
        )
        documents = list(yaml.safe_load_all(output))
        sources = [d for d in documents if d["kind"] == "GitRepository"]
        self.assertEqual(len(sources), 1)
        source = sources[0]
        self.assertEqual(source["metadata"]["name"], "nutrition")
        self.assertEqual(source["spec"]["secretRef"]["name"], "nutrition-git")
        self.assertEqual(source["spec"]["ref"], {"branch": "main"})
        self.assertTrue(source["spec"]["url"].endswith("/nutrition"))
        apps = [d for d in documents if d["kind"] == "Kustomization"]
        self.assertEqual(
            {d["metadata"]["name"] for d in apps},
            {"nutrition-production", "nutrition-staging"},
        )
        for app in apps:
            self.assertEqual(
                app["apiVersion"], "kustomize.toolkit.fluxcd.io/v1"
            )
            spec = app["spec"]
            self.assertEqual(spec["sourceRef"]["name"], "nutrition")
            self.assertNotIn("images", spec, "CI owns image tags")
            self.assertNotIn(
                "suspend", spec, "preserve operator suspension during adoption"
            )
            self.assertEqual(
                spec["postBuild"]["substituteFrom"][0]["name"],
                "cluster-settings",
            )
        # Given the existing staging child already inventories its Namespace,
        # when the new parent adopts it, neither may share a prune target.
        child_render = subprocess.check_output(
            [
                "kubectl",
                "kustomize",
                str(ROOT / "platform/k8s/overlays/staging"),
            ],
            text=True,
        )

        def namespaces(docs):
            return {
                d["metadata"]["name"] for d in docs if d["kind"] == "Namespace"
            }

        # Then preserve existing ownership rather than risking deletion on transfer.
        self.assertEqual(
            namespaces(yaml.safe_load_all(child_render)), {"nutrition-staging"}
        )
        self.assertEqual(namespaces(documents), {"nutrition-production"})
        manual = (entry / "apps/namespaces.yaml").read_text()
        self.assertEqual(
            namespaces(yaml.safe_load_all(manual)),
            {"nutrition-production", "nutrition-staging"},
        )

    def test_preview_workloads_fit_the_preview_role(self):
        # Given a branch manifest and the staging overlay that the controller builds
        generated = subprocess.check_output(
            [
                sys.executable,
                str(ROOT / ".circleci/scripts/generate_flux_preview.py"),
                "on",
                "1" * 40,
                "--dry-run",
                "--domain",
                "preview.example.test",
            ],
            text=True,
        )
        docs = list(yaml.safe_load_all(generated.split("\n", 1)[1]))
        self.assertEqual(
            next(d for d in docs if d["kind"] == "GitRepository")["spec"][
                "ref"
            ]["branch"],
            "on",
        )
        namespace = next(d for d in docs if d["kind"] == "Namespace")
        self.assertEqual(
            namespace["metadata"]["annotations"][
                "kustomize.toolkit.fluxcd.io/prune"
            ],
            "disabled",
        )
        spec = next(d["spec"] for d in docs if d["kind"] == "Kustomization")
        self.assertEqual(
            [item["newTag"] for item in spec["images"]], ["1" * 40] * 2
        )
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            shutil.copytree(ROOT / "platform/k8s", base / "k8s")
            # When Flux sets the target namespace and appends its generated patches
            overlay = base / "k8s/overlays/staging"
            path = overlay / "kustomization.yaml"
            config = yaml.safe_load(path.read_text())
            config["namespace"] = spec["targetNamespace"]
            config["patches"].extend(spec["patches"])
            config["images"] = spec["images"]
            path.write_text(json.dumps(config))
            result = subprocess.check_output(
                ["kubectl", "kustomize", str(overlay)], text=True
            )
        # Then the impersonated account never needs a cluster-scoped Namespace write
        for resource in yaml.safe_load_all(result):
            self.assertNotEqual(resource["kind"], "Namespace")
            self.assertEqual(
                resource["metadata"]["namespace"], spec["targetNamespace"]
            )
            if resource["kind"] == "Deployment" and resource["metadata"][
                "name"
            ] in ("nutrition-backend", "nutrition-webapp"):
                pod = resource["spec"]["template"]["spec"]
                for container in (
                    pod.get("initContainers", []) + pod["containers"]
                ):
                    self.assertTrue(
                        container["image"].endswith(":" + "1" * 40)
                    )

    def test_documented_bootstrap_and_preview_cutover(self):
        """The operator entry point cannot bypass the image/credential gates."""
        text = " ".join((ROOT / "platform/README.md").read_text().split())
        steps = [
            text.index(token)
            for token in (
                "platform/bootstrap.py create",
                "platform/bootstrap.py seed",
                "platform/bootstrap.py resume",
                "allowing normal CI deployments",
            )
        ]
        self.assertEqual(steps, sorted(steps))
        self.assertEqual(
            text.count('--expected-uids "$PRODUCTION_UID" "$STAGING_UID"'), 2
        )
        self.assertIn("rebase or update every active preview branch", text)
        self.assertIn("Do not rerun historical pipelines", text)
        self.assertIn("generate_flux_preview.py", text)

    def test_overlays_render_without_cluster_components(self):
        """Both overlays retain app storage and the ingress middleware."""
        for environment in ("production", "staging"):
            output = subprocess.check_output(
                [
                    "kubectl",
                    "kustomize",
                    str(ROOT / "platform/k8s/overlays" / environment),
                ],
                text=True,
            )
            documents = list(yaml.safe_load_all(output))
            kinds = {d["kind"] for d in documents}
            self.assertIn("PersistentVolumeClaim", kinds)
            self.assertIn("Middleware", kinds)
            self.assertFalse(
                kinds
                & {"HelmRelease", "HelmRepository", "CustomResourceDefinition"}
            )


if __name__ == "__main__":
    unittest.main()
