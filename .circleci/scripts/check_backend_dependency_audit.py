"""Enforce the high/critical threshold on production pip-audit findings."""

import json
import re
import sys
from typing import TextIO

import requests


def _severity(ghsa: str) -> str:
    """Read GitHub's severity from the corresponding OSV record."""
    response = requests.get(f"https://api.osv.dev/v1/vulns/{ghsa}", timeout=15)
    response.raise_for_status()
    record = response.json()
    if record["id"] != ghsa or record.get("withdrawn"):
        raise ValueError(f"Unexpected or withdrawn advisory for {ghsa}")
    severity = record["database_specific"]["severity"]
    if severity not in {"LOW", "MODERATE", "MEDIUM", "HIGH", "CRITICAL"}:
        raise ValueError(f"Unknown severity for {ghsa}")
    return severity


def _check_finding(package: str, finding: dict[str, object]) -> bool:
    """Report all matching advisories and flag any high or critical rating."""
    primary = finding["id"]
    aliases = finding["aliases"]
    if (
        not isinstance(primary, str)
        or not primary.strip()
        or not isinstance(aliases, list)
    ):
        raise ValueError(f"Invalid advisory for {package}")
    advisories = {
        identifier
        for identifier in [primary, *aliases]
        if re.fullmatch(
            r"GHSA-[a-z0-9]{4}-[a-z0-9]{4}-[a-z0-9]{4}", identifier
        )
    }
    if not advisories:
        raise ValueError(
            f"No GitHub severity available for {package} {primary}"
        )
    blocked = False
    for ghsa in sorted(advisories):
        severity = _severity(ghsa)
        print(package, primary, ghsa, severity)
        blocked |= severity in {"HIGH", "CRITICAL"}
    return blocked


def _evaluate(report: dict[str, object], status: int) -> int:
    """Reject incomplete scans and inconsistent exit codes before passing CI."""
    dependencies = report["dependencies"]
    if (
        "error" in report
        or not isinstance(dependencies, list)
        or not dependencies
    ):
        raise ValueError("Invalid pip-audit report")
    found = blocked = False
    for package in dependencies:
        name, version = package["name"], package["version"]
        findings = package["vulns"]
        if (
            "skip_reason" in package
            or not isinstance(findings, list)
            or not all(
                isinstance(item, str) and item.strip()
                for item in (name, version)
            )
        ):
            raise ValueError("Invalid or skipped dependency")
        for finding in findings:
            found = True
            blocked |= _check_finding(f"{name}=={version}", finding)
    if status != int(found):
        raise ValueError(f"Unexpected pip-audit status: {status}")
    return int(blocked)


def main(stream: TextIO, status: int) -> int:
    """Apply the production audit policy.

    Args:
        stream: JSON from pip-audit with aliases enabled.
        status: Original pip-audit exit code.

    Returns:
        Zero for a successful audit without blocking findings, one otherwise.
    """
    try:
        return _evaluate(json.load(stream), status)
    except (KeyError, TypeError, ValueError, requests.RequestException) as exc:
        print(f"Cannot verify production dependencies: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.stdin, int(sys.argv[1])))
