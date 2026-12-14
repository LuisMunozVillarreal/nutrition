# Nutrition application GitOps

This repository installs Nutrition only. Shared k3s, Flux bootstrap, Traefik
installation and additional file-provider routes belong to
[LuisMunozVillarreal/htpc-flux](https://github.com/LuisMunozVillarreal/htpc-flux).

## Preinstalled prerequisites

- Kubernetes with Flux controllers and source/kustomize CRDs already installed.
  The migration retains Flux v2.7.5, not an incidental upgrade.
- Traefik already installed with Kubernetes Ingress and CRD providers, the
  `traefik.containo.us` Middleware CRDs used by the current app, `websecure`, and
  the `letsencrypt` resolver. The shared repository retains chart 26.0.0 and
  app v2.10.6. Do not install a second controller from this repository.
- A default storage class, currently k3s `local-path`. Production uses the
  existing 8Gi `nutrition-postgres-data` PVC. A PVC manifest is not a data backup.
- `flux-system/cluster-settings` ConfigMap with a private `BASE_DOMAIN` value.
- `flux-system/nutrition-git` SSH Secret with `identity`, `identity.pub` and
  `known_hosts`, authorized to read this repository and preview branches.
  The cluster-owned `flux-system` GitRepository and Secret are not app sources.

## Entry points and installation

`k8s/base` and `k8s/overlays/{production,staging}` are the app workloads.
`flux/source.yaml` creates GitRepository `nutrition` on main.
`flux/apps` owns the production Namespace and the stable
`nutrition-production` and `nutrition-staging` Flux Kustomizations.
The staging workload overlay retains ownership of its existing Namespace. Do not
remove it from that child's prune inventory during migration. The imperative
namespace bootstrap file still creates both namespaces before Secret provisioning.
If an earlier parent revision already inventoried the staging Namespace, keep
parent pruning disabled while adopting this revision. Confirm the parent drops
only its inventory entry, the staging child still inventories the Namespace,
and the original Namespace and PVC UIDs survive before changing prune policy.

`flux/kustomization.yaml` combines the source and children for offline rendering.

For a new app installation on a prepared cluster, create the namespaces first:

```sh
kubectl --context "${KUBE_CONTEXT:?}" apply -f platform/flux/apps/namespaces.yaml
```

Provision the following Secrets in **both** namespaces using private files or
an existing secret store. Never put their values, deployment identifiers,
kubeconfig, database dumps or backup data in Git.

| Secret | Required keys |
| --- | --- |
| `nutrition-postgresql` | `postgresql-password` |
| `nutrition-gemini-api-key` | `gemini-api-key` |
| `nutrition-django-secret-key` | `secret-key` |
| `nutrition-webapp-nextauth-secret` | `nextauth-secret` |
| `nutrition-gcp-db-backup-credentials` | `nutrition-gcp-db-backup-credentials.json` |
| `nutrition-health-sync-secrets` | `token-pepper`, `trusted-proxy-cidrs`; optional `token-pepper-fallbacks` |

On a new cluster, if your secret manager does not create Kubernetes Secrets,
export the approved bytes to a protected directory outside the checkout, one
subdirectory per namespace and Secret. Use exactly the table's key names as
filenames, without trailing newlines in passwords or tokens. In Bash:

```bash
set +x
set -euo pipefail
: "${KUBE_CONTEXT:?}" "${PRIVATE_DIR:?}"
for ns in nutrition-production nutrition-staging; do
  for name in nutrition-postgresql nutrition-gemini-api-key nutrition-django-secret-key \
      nutrition-webapp-nextauth-secret nutrition-gcp-db-backup-credentials nutrition-health-sync-secrets; do
    kubectl --context "$KUBE_CONTEXT" -n "$ns" create secret generic "$name" \
      --from-file="$PRIVATE_DIR/$ns/$name/"
  done
done
```

`create` intentionally fails if a Secret already exists. After interruption,
verify existing names and keys privately and create only the missing ones;
never rotate a password under an initialized database. For the app Git Secret,
register a separate read-only deploy key on the Nutrition repository and verify
the Git host key independently. Create `nutrition-git` the same way in
`flux-system`, from a directory containing only the three SSH files listed above.
Do not grant this key access to the cluster repository. For a standalone install
only (not when the cluster root already supplies settings), create the settings
from a private file containing the approved domain with no trailing newline:

```sh
kubectl --context "${KUBE_CONTEXT:?}" -n flux-system create configmap cluster-settings \
  --from-file="BASE_DOMAIN=${PRIVATE_DIR:?}/BASE_DOMAIN"
```

The active PostgreSQL Deployment does not consume the legacy Helm init-script
Secret. Do not edit a tracked SQL file to hold a password. Backup credentials
need external object-store access; staging restores from that store. A fresh
production PVC is empty, not a restored database.

**Recovery is not an empty install.** Before resuming either child, restore the
intended production database to `nutrition-production/nutrition-postgres-data`
using an approved volume restore or a separately isolated PostgreSQL restore.
Confirm the bound PV, restored database role/password, schema and known records
against the recovery point, then stop the restore writer before handing the volume to the Deployment. Restore the original
Django, NextAuth and token-pepper material where identity continuity is needed.
Verify access to uploaded media in the separate application object store; a
PostgreSQL dump contains references, not those objects. Re-enabling production
also starts the scheduled backup; re-enabling staging may restore a backup on
startup. An empty production database can become the newest backup. Keep both
suspended until data, external credentials and the chosen backup are verified,
or the owner has explicitly approved an empty install.

Choose one owner for the app entry points:

- With htpc-flux, its root owns GitRepository `nutrition` and Kustomization
  `nutrition-apps`, whose path is `./platform/flux/apps`. Follow that repository's
  activation runbook; do not also reconcile the combined entry from another root.
- For an independently operated cluster with all prerequisites already met,
  install only the source first with
  `kubectl --context "$KUBE_CONTEXT" apply -f platform/flux/source.yaml`.
  Wait for `nutrition` to be Ready at the approved main revision. Do not apply
  the combined entry point to an empty cluster: absent image overrides would
  allow the workload manifests' `latest` images to run.

### Fresh-install image bootstrap

This is an explicitly authorized operator procedure, not a CI deployment.
Use Python 3.10 or newer, PyYAML and kubectl from the approved Nutrition checkout. Confirm
`KUBE_CONTEXT` and the expected `kube-system` namespace UID privately. Keep CI frozen and `nutrition-apps` suspended, if
present. No other reconciler may create the children during this procedure.
Provision the prerequisites and Secrets above before proceeding.

Select already-published, approved backend and webapp images. Supply their full
40-character lowercase commit SHA tags as `BACKEND_SHA` and `WEBAPP_SHA` through
the operator environment. Verify registry provenance and that these SHA tags are
immutable. Record the pulled digests and verify the backend serves `/healthz/`
on port 8080 with the shipped probes and the chosen webapp works with its API.
A previously published backend in the disposable rehearsal lacked that route;
a SHA-shaped tag or successful registry pull alone is insufficient. The helper
validates tag syntax, not image compatibility or registry contents. Keep the
selected tags and digests in the private release record and retain the images
in a restorable registry or archive outside the cluster. Normal CI publishes
both commit and `latest` tags; do not rebuild over a recorded recovery tag or
assume a skip-CI commit published either image. Never use
`latest`, a branch tag, or republish different images under the approved SHA tags.

```sh
python3 platform/bootstrap.py create --context "$KUBE_CONTEXT"
```

After successful creation, record both original UIDs in the private installation
record. Use these same values for every `seed` and `resume`, including retries.
Never refresh a checkpoint from a replacement object. If the original record
is unavailable, stop and investigate before proceeding.

```sh
PRODUCTION_UID=$(kubectl --context "$KUBE_CONTEXT" -n flux-system get kustomization nutrition-production -o jsonpath='{.metadata.uid}')
STAGING_UID=$(kubectl --context "$KUBE_CONTEXT" -n flux-system get kustomization nutrition-staging -o jsonpath='{.metadata.uid}')
```

```sh
python3 platform/bootstrap.py seed --context "$KUBE_CONTEXT" \
  --expected-uids "$PRODUCTION_UID" "$STAGING_UID" \
  --backend-sha "$BACKEND_SHA" --webapp-sha "$WEBAPP_SHA"
```

Without a recovery checkpoint, `create` refuses existing children and creates both with `spec.suspend: true`
from their first API write. `seed` checks both are bootstrap-created and suspended,
patches both image overrides, then reads back and verifies both children. Neither
command resumes them. Existing installations must use the migration runbook,
not this helper. Creation, seeding and resumption use the retained field manager
`flux-client-side-apply`. With the pinned kustomize-controller, default kubectl
managers can lose both fields during parent SSA adoption, allowing `latest` to
reconcile before approval. Omitting fields from the parent is not sufficient.
The normal entry manifests must still omit `spec.images` and `spec.suspend`;
do not add permanent bootstrap defaults to those manifests.

With htpc-flux, now enable the parent using its installation runbook while the
children remain suspended. Read back UIDs, suspension, both image overrides and
`metadata.managedFields` with `kubectl get --show-managed-fields -o json`. Before
and after parent reconciliation, verify `flux-client-side-apply` owns `f:images`
and `f:suspend` under `fieldsV1.f:spec`. Repeat parent reconciliation and verify
again. On a standalone cluster no parent activation is needed. Then explicitly
approve the first rollout and run:

```sh
python3 platform/bootstrap.py resume --context "$KUBE_CONTEXT" \
  --expected-uids "$PRODUCTION_UID" "$STAGING_UID" \
  --backend-sha "$BACKEND_SHA" --webapp-sha "$WEBAPP_SHA"
```

`resume` verifies both children's exact approved overrides before any resume
write, uses resource-version guards, then reads back the resulting state.
The two objects are not a transaction. If an action fails, freeze CI, inspect
both objects privately in the same verified cluster, and compare UIDs, marker,
source, path, suspension and image pair with the operator's checkpoint. Never
delete/recreate a child to retry.

- Partial **create**: with the parent still stopped, confirm exactly one original
  marked child exists, suspended and without images. Repeat the `create` command
  with `--completed-uid "$COMPLETED_UID"` for that survivor. Only the missing
  child is created. If both were created despite a lost response, verify both
  before continuing to seed.
- Partial **seed**: confirm both original children are suspended, each with no
  overrides or the original approved pair. Repeat `seed` with the same SHA tags.
- Partial **resume**: confirm both original children have the approved images,
  the first child resumed **by this operation** is healthy and no competing rollout
  is active. Repeat the `resume` command with the same SHA tags and
  `--completed-uid "$COMPLETED_UID"` for that active child. Only the suspended
  child is patched. If both resumed despite a lost response, verify rollout
  instead of patching again. An unknown UID, lost suspension, drift or unverified
  image pair is not a retry checkpoint. Stop and investigate it.

If adoption drops fields, stop the parent, suspend children and contain any started
workloads before recovery. A changed field-manager flag on a merge/JSON patch
does not repair erased ownership. Follow htpc-flux's migration runbook for an
explicit minimal server-side apply repair and repeated adoption checks; this
fresh-install helper never repairs or adopts an existing installation.

Verify Ready conditions, source revision and actual workload images before
allowing normal CI deployments. Normal CI preflight intentionally rejects
suspended children and cannot seed this bootstrap. After explicit resumption,
CI continues patching the same `spec.images` SHA tags; no image automation or
CI auto-resume is introduced.

## Existing-cluster migration warning

**Do not merge this extraction before the old root has been suspended and its
pruning disabled.** The old root points at `platform/clusters/k3s` with
`prune: true`. The staged procedure is in htpc-flux's `docs/migration.md`.
Provision `nutrition-git` and switch existing main/preview sources before rotating
the cluster Git credential. Preserve image tags, app suspension state and PVCs.
No live migration or recovery drill is performed by this PR.

## Preview and CI contract

Preview GitRepositories still track their own PR branches. They now authenticate
with `nutrition-git`, not the cluster bootstrap key. Existing previews must have
their Secret reference migrated before the old key is replaced. Namespace-scoped
preview RBAC, target namespaces, settings substitution and image selection are
unchanged. Before unfreezing deployments, rebase or update every active preview
branch so its `.circleci/scripts/generate_flux_preview.py` uses `nutrition-git`.
Inspect the generator at each branch's exact deployment commit, not just main.
Check the SSH URL, credential reference and both commit-tag image overrides.
Verify the applied source revision matches that CI commit before accepting a
preview: a branch can advance while an older job is still running.
Patching live sources alone is insufficient: an old branch can recreate the
`flux-system` credential reference on its next deployment. Do not rerun historical
pipelines whose checked-out generator uses `flux-system`; start a new pipeline
from the verified updated commit instead. Keep superseded queued jobs cancelled.
Freeze branch deletions and cleanup jobs too until their cluster credential is
reissued. Supply a kubeconfig for the **recovered cluster** to the CircleCI
`kubeconfig` context and the GitHub cleanup Action (`KUBECONFIG_DATA_BASE64`).
Check its API endpoint, CA, identity, expiry and required authorization privately.
An old kubeconfig or a Git deploy key is not a replacement. Restore the `Docker`
context's `DOCKER_LOGIN` and `DOCKER_PASSWORD` for the image build jobs and the
project's `GCLOUD_SERVICE_KEY` where the backend CI jobs expect it. Keep all
values outside Git. Flux alone uses the read-only SSH deploy key after checkout;
the CI jobs do not need its private key. Verify existing preview URLs use the
canonical Nutrition SSH repository as well as `nutrition-git` before rotation.

Branch workloads receive the staging backup credential and may restore a database
copy. Restrict preview execution to authorized branches and validate read access
and data-use authorization before unfreezing. Preview cleanup deletes its Namespace
and its PVC; never use branch deletion as a stable-data recovery mechanism.

The migration branch is published with `[skip ci]` to avoid an unauthorized live
preview deployment. After operator approval and credential preparation, run the
normal CI pipeline and verify terminal preview and E2E jobs before calling it
ready for deployment.

## Offline verification

With Python 3, PyYAML, pytest, pytest-mock, click and kubectl installed:

```sh
python3 -m unittest discover -s platform/tests -v
python3 -m pytest .circleci/scripts/ -q
```

The app contract renders both overlays and the standalone Flux entry without
contacting the Kubernetes API. The preflight suite below is also stdlib-only.

### Disposable real-Flux regression

`platform/tests/real_flux_bootstrap.py` is opt-in and never runs in normal CI.
Use only an explicitly authorized disposable cluster with the pinned Flux
controllers and a credential-free, local HTTP Nutrition Git fixture on `main`.
Supply its clean local Git tree, approved Git author/committer environment, an
absolute identity-checking kubectl wrapper, context and independently verified
`kube-system` UID:

```sh
python3 platform/tests/real_flux_bootstrap.py \
  --context "$TEST_CONTEXT" --expected-cluster-uid "$TEST_CLUSTER_UID" \
  --kubectl "$TEST_KUBECTL" --source-tree "$TEST_SOURCE_TREE" \
  --confirm-disposable
```

It imports the actual helper, rebinding only child names and the fixture manifest
location. Empty overlay fixtures cannot launch workloads, backups or restores.
It checks creation, SHA seeding, repeated actual parent adoption, explicit resume,
image/suspension/UID preservation and minimal SSA repair after erased ownership.
It also executes both image-patch commands from `.circleci/config.yml` for two
successive synthetic releases. Each backend-first and webapp stage must survive
repeated unchanged parent reconciliation and a Git-driven parent metadata change.
An unchanged parent can skip apply, so that check alone does not prove that CI
image ownership survives Flux's manager cleanup. Both CI patches must use the
retained `flux-client-side-apply` manager, just like bootstrap writes. The adopting
children use the stable `v1` API: the disposable test also exposed ownership loss
after active reconciliation with the legacy `v1beta2` manifests, even with the
retained manager. Changing only the manager was not enough for that lifecycle.
No Kubernetes or Flux behavior is mocked. Cleanup deletes and verifies absence
of test Kustomizations and removes this run's fixture files in a local Git commit.
Synthetic commit history remains for inspection and is never pushed. This does
not test application deployment, registry provenance or E2E.

## Main deployment preflight

Both main-branch staging and production rollouts run
`.circleci/scripts/deployment_preflight.py` before patching images. It only reads
Flux Kustomizations and the required Secrets in the target namespace. A suspended
Kustomization blocks deployment: an operator must decide when to explicitly
resume it using the instruction in the failure message, then rerun deployment.
CI never resumes it automatically.

The preflight checks required keys for Django, Gemini, PostgreSQL, NextAuth,
mounted backup credentials, and health-sync. Health-sync needs a nonempty
`token-pepper` distinct from Django's `secret-key`. Both must be literal values,
not environment references. Proxy configuration needs nonempty comma-separated
IPv4/IPv6 `trusted-proxy-cidrs` with no whitespace, host bits, or universal `/0`
network. Optional
`token-pepper-fallbacks` are not required. Supply real values through the existing
Secret management process; never put them in repository files or logs.
Failures report only fixed resource/key identifiers, never Secret values or raw
kubectl errors. A passing preflight checks prerequisites, not rollout readiness.

The shipped backend includes container-local nginx, which connects to Django
through loopback and appends its upstream peer to `X-Forwarded-For`. Provision
`trusted-proxy-cidrs` for the verified direct peer, not a guessed cluster network.
The existing one-hop count conservatively groups ingress traffic by that upstream
proxy. Do not increase it merely to recover the original client address: first
restrict or validate upstream access so direct Service callers cannot spoof
additional forwarded entries. This preflight does not validate network topology.

The explicit key contract is checked against deployment manifests by stdlib
unittest tests in the `chart-contract-tests` CI job. Run them locally without
cluster access:

```sh
python3 -m unittest discover -s .circleci/scripts -p 'test_deployment_preflight.py'
```
