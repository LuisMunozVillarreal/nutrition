"""Check the production pip-audit severity gate without network access."""

import json
from io import StringIO

import check_backend_dependency_audit as audit
import pytest
import requests
from requests_mock import Mocker

GHSA = "GHSA-rr9w-vmjp-9cg9"
CVE = "CVE-2026-137940"
URL = f"https://api.osv.dev/v1/vulns/{GHSA}"
FINDING = {"id": CVE, "aliases": [GHSA]}


def _report(*findings: object) -> str:
    """Build a pip-audit JSON report for one production package."""
    package = {"name": "pillow", "version": "13.0.0", "vulns": findings}
    return json.dumps({"dependencies": [package], "fixes": []})


def test_medium_is_reported_without_blocking(
    requests_mock: Mocker, capsys: pytest.CaptureFixture[str]
) -> None:
    """Keep the advisory visible even when it does not block deployment.

    Args:
        requests_mock: Mock OSV responses.
        capsys: Captured CI output.
    """
    requests_mock.get(
        URL, json={"id": GHSA, "database_specific": {"severity": "MODERATE"}}
    )
    if audit.main(StringIO(_report(FINDING)), 1) != 0:
        pytest.fail("A moderate advisory blocked the audit")
    output = capsys.readouterr().out
    if not all(item in output for item in (CVE, "MODERATE", "pillow")):
        pytest.fail("The non-blocking finding was not reported")


@pytest.mark.parametrize(
    "severity", ["LOW", "MEDIUM", "HIGH", "CRITICAL", "UNKNOWN", None]
)
def test_mixed_severities(requests_mock: Mocker, severity: str | None) -> None:
    """Check every advisory even when the first one is non-blocking.

    Args:
        requests_mock: Mock OSV responses.
        severity: Severity of the second advisory.
    """
    other = "GHSA-xmww-55xg-h3vc"
    requests_mock.get(
        URL, json={"id": GHSA, "database_specific": {"severity": "LOW"}}
    )
    requests_mock.get(
        f"https://api.osv.dev/v1/vulns/{other}",
        json={"id": other, "database_specific": {"severity": severity}},
    )
    report = _report(FINDING, {"id": other, "aliases": []})
    if audit.main(StringIO(report), 1) != int(
        severity not in {"LOW", "MEDIUM"}
    ):
        pytest.fail(f"Unexpected result for {severity}")


def test_clean_scan_passes() -> None:
    """Accept an audited package without findings."""
    if audit.main(StringIO(_report()), 0) != 0:
        pytest.fail("Clean audit failed")


@pytest.mark.parametrize(
    ("report", "status"),
    [
        (_report(), 1),
        (_report(), 137),
        ("not JSON", 0),
        ('{"dependencies":[]}', 0),
        ('{"dependencies":[{"name":"pkg","vulns":[]}]}', 0),
        ('{"dependencies":[{"name":123,"version":"1","vulns":[]}]}', 0),
        ('{"dependencies":[{"name":"a","skip_reason":"unavailable"}]}', 0),
        (_report(None), 1),
        (_report({"id": CVE, "aliases": []}), 1),
        (_report({"id": CVE, "aliases": GHSA}), 1),
    ],
)
def test_incomplete_scan_fails(report: str, status: int) -> None:
    """Reject missing data, unknown advisories and scanner errors.

    Args:
        report: Scanner output.
        status: Scanner exit status.
    """
    if audit.main(StringIO(report), status) != 1:
        pytest.fail("An incomplete scan passed")


def test_severity_lookup_failure_blocks(requests_mock: Mocker) -> None:
    """Never interpret a service outage as a low severity.

    Args:
        requests_mock: Mock OSV responses.
    """
    requests_mock.get(URL, exc=requests.Timeout)
    if audit.main(StringIO(_report(FINDING)), 1) != 1:
        pytest.fail("Missing severity passed")
