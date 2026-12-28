"""Verify that Flux and the preview Deployments match this pipeline."""

import os
import sys

from deployment_preflight import PreflightError, read_resource


def check_preview(kustomization: str, namespace: str) -> None:
    """Check the applied revision, Ready generation and workload images.

    Args:
        kustomization: Flux preview Kustomization name.
        namespace: Target preview namespace.

    Raises:
        PreflightError: If Flux or a Deployment is not current.
    """
    sha = os.environ["CIRCLE_SHA1"]
    revision = f"{os.environ['CIRCLE_BRANCH']}@sha1:{sha}"
    flux = read_resource("kustomization", kustomization, "flux-system")
    generation = flux["metadata"]["generation"]
    status = flux["status"]
    if (
        not generation
        or flux["spec"].get("suspend", False)
        or status.get("observedGeneration") != generation
        or status.get("lastAppliedRevision") != revision
        or not any(
            condition["type"] == "Ready"
            and condition["status"] == "True"
            and condition.get("observedGeneration") == generation
            for condition in status.get("conditions", [])
        )
    ):
        raise PreflightError("Flux is not ready at the expected revision.")

    for component in ("backend", "webapp"):
        name = f"nutrition-{component}"
        deployment = read_resource("deployment", name, namespace)
        pod = deployment["spec"]["template"]["spec"]
        image = f"luismunozvillarreal/{name}:{sha}"
        required = {"containers": component}
        if component == "backend":
            required["initContainers"] = "db-restore"
        for group, container in required.items():
            if not any(
                item["name"] == container and item["image"] == image
                for item in pod.get(group, [])
            ):
                raise PreflightError(f"Waiting for the {container} image.")


if __name__ == "__main__":
    try:
        check_preview(sys.argv[1], sys.argv[2])
    except PreflightError as error:
        sys.exit(str(error))
    except (AttributeError, KeyError, TypeError):
        sys.exit("Incomplete preview status.")
