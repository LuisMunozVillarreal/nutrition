"""Request-level history for authenticated health-sync uploads."""

import datetime
import sqlite3
import threading
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing

import pytest
from django.db import IntegrityError, connection, connections
from django.test import Client
from django.utils import timezone

from apps.exercises.models import DaySteps, Exercise
from apps.health_sync import services, views
from apps.health_sync.models import (
    HealthSyncDevice,
    HealthSyncGrant,
    HealthSyncUploadReceipt,
)
from tests.health_sync.test_activity_api import _record
from tests.health_sync.test_api import post_json


@pytest.mark.django_db(transaction=True)
@pytest.mark.skipif(
    connection.vendor != "sqlite", reason="SQLite write contention"
)
def test_concurrent_empty_uploads(user, tmp_path, monkeypatch):
    """Both legacy requests can write without upgrading a read transaction."""
    token, device = HealthSyncDevice.issue(user, "Phone")
    path = tmp_path / "admission.sqlite3"
    # Django's shared-cache in-memory test DB uses different locking rules.
    with closing(sqlite3.connect(path)) as db:
        connection.connection.backup(db)
    authenticated = threading.Barrier(2, timeout=10)
    inserting = threading.Barrier(2, timeout=10)
    parse = views.parse_records

    def after_auth(payload):
        authenticated.wait()
        return parse(payload)

    def before_insert(execute, sql, params, many, context):
        if sql.lstrip().upper().startswith("INSERT INTO"):
            inserting.wait()
        return execute(sql, params, many, context)

    def upload():
        connection.settings_dict = {**connection.settings_dict, "NAME": path}
        try:
            with connection.execute_wrapper(before_insert):
                return post_json(
                    Client(), "/api/health-sync/steps/", {"records": []}, token
                ).status_code
        finally:
            connections.close_all()

    monkeypatch.setattr(views, "parse_records", after_auth)
    with ThreadPoolExecutor(max_workers=2) as pool:
        uploads = [pool.submit(upload) for _ in range(2)]
        assert [future.result(timeout=20) for future in uploads] == [200, 200]
    with closing(sqlite3.connect(path)) as db:
        assert db.execute(
            "SELECT count(*) FROM health_sync_healthsyncuploadreceipt "
            "WHERE device_id = ? AND client_version IS NULL AND client_build IS NULL",
            (device.pk,),
        ).fetchone() == (2,)


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("expiry", ["device", "grant"])
def test_expiry_during_admission_rolls_back_receipt(user, mocker, expiry):
    """Reject a credential that reaches its expiry as the insert acquires its lock."""
    _, device = HealthSyncDevice.issue(user, "Phone")
    deadline = device.expires_at
    if expiry == "grant":
        deadline -= datetime.timedelta(minutes=1)
        HealthSyncGrant.objects.create(
            device=device, access_expires_at=deadline
        )
    clock = mocker.patch.object(
        timezone, "now", return_value=deadline - datetime.timedelta(seconds=1)
    )

    def advance_after_insert(execute, sql, params, many, context):
        result = execute(sql, params, many, context)
        if sql.startswith("INSERT INTO health_sync_healthsyncuploadreceipt"):
            clock.return_value = deadline
        return result

    with connection.execute_wrapper(advance_after_insert):
        assert not device.admit_upload("steps", None, None)
    assert not device.upload_receipts.exists()


@pytest.mark.django_db
def test_device_upload_history(client, user_factory):
    """Keep one snapshot per admitted request, even for legacy or empty batches."""
    token, device = HealthSyncDevice.issue(user_factory(), "Phone")
    uploads = [
        ("steps", {"client_version": "1.2", "client_build": 17}),
        (
            "activities",
            {"client_version": "v" * 64, "client_build": 2147483647},
        ),
        ("steps", {"client_build": 1}),
        ("activities", {"client_version": "2.0"}),
        ("steps", {}),
    ]
    for kind, metadata in uploads:
        response = post_json(
            client,
            f"/api/health-sync/{kind}/",
            {"records": [], **metadata},
            token,
        )
        assert response.status_code == 200

    assert list(
        device.upload_receipts.order_by("pk").values_list(
            "kind", "client_version", "client_build"
        )
    ) == [
        (
            kind,
            meta.get("client_version"),
            meta.get("client_build"),
        )
        for kind, meta in uploads
    ]


@pytest.mark.django_db
@pytest.mark.parametrize(
    "field,invalid",
    [
        ("client_version", [None, 1, "", "   ", "v" * 65, "v\x00", "\ud800"]),
        ("client_build", [None, True, "1", 1.0, 0, -1, 2147483648]),
    ],
)
def test_invalid_metadata_is_rejected(client, user_factory, field, invalid):
    """Reject malformed metadata without creating a receipt or echoing the value."""
    token, device = HealthSyncDevice.issue(user_factory(), "Phone")
    for value in invalid:
        response = post_json(
            client,
            "/api/health-sync/activities/",
            {
                "records": [],
                field: value,
            },
            token,
        )
        assert response.status_code == 400
        assert response.json()["error"].startswith(field)
    assert not device.upload_receipts.exists()


@pytest.mark.django_db
@pytest.mark.parametrize("kind", ["steps", "activities"])
def test_receipt_failure_prevents_import(
    client, user_factory, day_factory, mocker, kind
):
    """A receipt must exist before any record is imported."""
    user = user_factory()
    if kind == "steps":
        date = timezone.localdate()
        record = {
            "date": date.isoformat(),
            "steps": 42,
            "observed_at": timezone.now().isoformat(),
        }
        model = DaySteps
    else:
        record = _record()
        date = datetime.datetime.fromisoformat(record["start_time"]).date()
        model = Exercise
    day = day_factory(plan__user=user, day=date)
    token, device = HealthSyncDevice.issue(user, "Phone")
    mocker.patch.object(
        HealthSyncDevice,
        "admit_upload",
        side_effect=IntegrityError("receipt failed"),
    )
    with pytest.raises(IntegrityError, match="receipt failed"):
        post_json(
            client, f"/api/health-sync/{kind}/", {"records": [record]}, token
        )
    assert not model.objects.filter(day=day).exists()
    device.refresh_from_db()
    assert device.last_success_at is None
    assert not device.upload_receipts.exists()


@pytest.mark.django_db(transaction=True)
def test_interrupted_batch_retains_first_record(
    client, user, day_factory, mocker
):
    """An interruption cannot undo a prior record or remove its admission receipt."""
    today = timezone.localdate()
    day = day_factory(plan__user=user, day=today)
    token, device = HealthSyncDevice.issue(user, "Phone")
    records = [
        {
            "date": (today - datetime.timedelta(days=n)).isoformat(),
            "steps": 42,
            "observed_at": timezone.now().isoformat(),
        }
        for n in range(2)
    ]
    mocker.patch.object(
        services,
        "_sync_day_ids",
        side_effect=[[day.pk], IntegrityError("interrupted")],
    )
    with pytest.raises(IntegrityError, match="interrupted"):
        post_json(
            client, "/api/health-sync/steps/", {"records": records}, token
        )
    assert DaySteps.objects.filter(day=day, steps=42).exists()
    assert device.upload_receipts.count() == 1
    device.refresh_from_db()
    assert device.last_success_at is None


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize("loss", ["before_record", "before_success", "owner"])
def test_deletion_after_receipt_returns_unauthorized(
    client, user, day_factory, mocker, loss
):
    """Report a deleted credential without reviving it or stranding an FK write."""
    today = timezone.localdate()
    day = day_factory(plan__user=user, day=today)
    token, device = HealthSyncDevice.issue(user, "Phone")
    sync = views.sync_records

    def sync_then_disappear(credential, records):
        if loss == "owner":
            user.delete()
        elif loss == "before_record":
            device.delete()
        result = sync(credential, records)
        if loss == "before_success":
            device.delete()
        return result

    mocker.patch.object(views, "sync_records", sync_then_disappear)
    record = {
        "date": today.isoformat(),
        "steps": 42,
        "observed_at": timezone.now().isoformat(),
    }
    response = post_json(
        client, "/api/health-sync/steps/", {"records": [record]}, token
    )
    assert response.status_code == 401
    assert response.json() == {"error": "Authentication required"}
    assert not HealthSyncDevice.objects.exists()
    assert not HealthSyncUploadReceipt.objects.exists()
    assert DaySteps.objects.filter(day_id=day.pk).exists() == (
        loss == "before_success"
    )


@pytest.mark.django_db(transaction=True)
@pytest.mark.parametrize(
    "loss",
    [
        "delete",
        "revoke",
        "rotate",
        "expire",
        "grant_expiry",
        "deactivate",
        "delete_owner",
    ],
)
def test_upload_rechecks_authorization(
    client, user_factory, day_factory, mocker, loss
):
    """Authorization lost after bearer lookup rejects the whole request."""
    user = user_factory()
    day = day_factory(plan__user=user, day=timezone.localdate())
    token, device = HealthSyncDevice.issue(user, "Phone")
    grant = HealthSyncGrant.objects.create(
        device=device, access_expires_at=device.expires_at
    )
    parse = views.parse_records

    def parse_then_invalidate(payload):
        records = parse(payload)
        if loss == "delete":
            device.delete()
        elif loss == "revoke":
            device.revoke()
        elif loss == "rotate":
            HealthSyncDevice.objects.filter(pk=device.pk).update(
                token_hash="a" * 64
            )
        elif loss == "expire":
            HealthSyncDevice.objects.filter(pk=device.pk).update(
                expires_at=timezone.now()
            )
        elif loss == "grant_expiry":
            HealthSyncGrant.objects.filter(pk=grant.pk).update(
                access_expires_at=timezone.now()
            )
        elif loss == "deactivate":
            type(user).objects.filter(pk=user.pk).update(is_active=False)
        else:
            user.delete()
        return records

    mocker.patch.object(views, "parse_records", parse_then_invalidate)
    record = {
        "date": day.day.isoformat(),
        "steps": 42,
        "observed_at": timezone.now().isoformat(),
    }
    # An empty upload skips the success timestamp but still writes a receipt.
    response = post_json(
        client,
        "/api/health-sync/steps/",
        {"records": [] if loss == "delete" else [record]},
        token,
    )
    assert response.status_code == 401
    assert response.json() == {"error": "Authentication required"}
    assert not DaySteps.objects.exists()
    assert not HealthSyncUploadReceipt.objects.exists()
    assert not HealthSyncDevice.objects.exclude(last_success_at=None).exists()
