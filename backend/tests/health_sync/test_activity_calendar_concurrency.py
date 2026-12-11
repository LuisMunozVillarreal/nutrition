"""PostgreSQL lock compatibility for health-sync uploads and calendar deletes."""

import datetime
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from queue import Queue
from types import SimpleNamespace

import pytest
from django.db import connection, connections, transaction
from django.utils import timezone

from apps.exercises.models import Exercise
from apps.exercises.schema import ExerciseMutation
from apps.foods.models import CupboardItem, CupboardItemConsumption, Serving
from apps.health_sync import views
from apps.health_sync.models import (
    ActivityImport,
    HealthSyncDevice,
    HealthSyncUploadReceipt,
)
from apps.health_sync.services import parse_records
from apps.plans.locks import lock_plan_owner
from apps.plans.models import Day, Intake
from apps.users.models import User
from tests.health_sync.test_api import post_json

pytestmark = [
    pytest.mark.django_db(transaction=True),
    pytest.mark.skipif(
        connection.vendor != "postgresql",
        reason="PostgreSQL row locks required",
    ),
]


def _connection_pid():
    """Bound worker SQL and identify its independent PostgreSQL connection."""
    with connection.cursor() as cursor:
        cursor.execute("SET lock_timeout = '8s'")
        cursor.execute("SET statement_timeout = '12s'")
        cursor.execute("SELECT pg_backend_pid()")
        return cursor.fetchone()[0]


def test_account_delete_cascades_receipt_committed_after_collection(
    user, client
):
    """Delete a late receipt even after the collector cleaned up children."""
    token, device = HealthSyncDevice.issue(user, "Phone")
    owner_id = user.pk

    def upload():
        try:
            _connection_pid()
            response = post_json(
                client, "/api/health-sync/steps/", {"records": []}, token
            )
            assert response.status_code == 200
            return device.upload_receipts.get().pk
        finally:
            connections.close_all()

    receipt_ids = []

    def before_device_delete(execute, sql, params, many, context):
        if sql.startswith('DELETE FROM "health_sync_healthsyncdevice"'):
            with ThreadPoolExecutor(max_workers=1) as pool:
                receipt_ids.append(pool.submit(upload).result(timeout=15))
        return execute(sql, params, many, context)

    with connection.execute_wrapper(before_device_delete):
        user.delete()
    assert len(receipt_ids) == 1
    assert not User.objects.filter(pk=owner_id).exists()
    assert not HealthSyncDevice.objects.filter(pk=device.pk).exists()
    assert not HealthSyncUploadReceipt.objects.filter(
        pk=receipt_ids[0]
    ).exists()


def test_account_delete_wins_at_receipt_admission(user, client, monkeypatch):
    """Resume an authenticated upload after the collector deletes its device."""
    token, device = HealthSyncDevice.issue(user, "Phone")
    delete_pid = _connection_pid()
    upload_pid = Queue()
    device_deleted = threading.Event()

    def pause_after_auth(payload):
        upload_pid.put(_connection_pid())
        assert device_deleted.wait(timeout=10)
        return parse_records(payload)

    def upload():
        try:
            return post_json(
                client, "/api/health-sync/steps/", {"records": []}, token
            )
        finally:
            connections.close_all()

    def after_device_delete(execute, sql, params, many, context):
        result = execute(sql, params, many, context)
        if sql.startswith('DELETE FROM "health_sync_healthsyncdevice"'):
            device_deleted.set()
            _wait_for_blocker(waiter_pid, delete_pid)
        return result

    monkeypatch.setattr(views, "parse_records", pause_after_auth)
    with ThreadPoolExecutor(max_workers=1) as pool:
        future = pool.submit(upload)
        waiter_pid = upload_pid.get(timeout=10)
        with connection.execute_wrapper(after_device_delete):
            user.delete()
        response = future.result(timeout=15)
    assert response.status_code == 401
    assert response.json() == {"error": "Authentication required"}
    assert not User.objects.filter(pk=device.user_id).exists()
    assert not HealthSyncDevice.objects.filter(pk=device.pk).exists()
    assert not HealthSyncUploadReceipt.objects.exists()


def _wait_for_blocker(waiter_pid, blocker_pid):
    """Wait for a database-confirmed dependency rather than assuming timing."""
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        with connection.cursor() as cursor:
            cursor.execute("SELECT pg_blocking_pids(%s)", [waiter_pid])
            if blocker_pid in cursor.fetchone()[0]:
                return
        time.sleep(0.01)
    pytest.fail("The competing writer never waited on the expected connection")


@pytest.mark.parametrize("parent", ["day", "weekplan", "measurement"])
@pytest.mark.parametrize("bulk", [False, True])
def test_calendar_delete_allows_recipe_owner_fk_at_commit(
    imported_activity,
    food_product_factory,
    cupboard_item_factory,
    recipe_factory,
    recipe_ingredient_factory,
    intake_factory,
    parent,
    bulk,
):
    """A cook holding stock can commit while a calendar cascade waits for it."""
    # The checkpoints force stock -> deferred owner FK against owner -> stock.
    # pylint: disable=too-many-locals,too-many-statements
    # pylint: disable=too-many-arguments,too-many-positional-arguments
    exercise, _token, _record = imported_activity
    day = exercise.day
    owner = day.plan.user
    root = {
        "day": day,
        "weekplan": day.plan,
        "measurement": day.plan.measurement,
    }[parent]
    product = food_product_factory(size=100, size_unit="g", num_servings=10)
    serving = Serving.objects.create(
        food=product, serving_size=10, serving_unit="g"
    )
    stock = cupboard_item_factory(
        owner=owner, food=product, consumed_perc=Decimal("5")
    )
    intake = intake_factory(day=day, food=serving, num_servings=1)
    stock.refresh_from_db()
    assert stock.consumed_perc == Decimal("15")
    recipe = recipe_factory()
    recipe_ingredient_factory(recipe=recipe, food=serving, num_servings=1)
    imported = ActivityImport.objects.get(exercise=exercise)
    interval = (imported.start_time, imported.end_time)
    stock_locked = threading.Event()
    owner_locked = threading.Event()
    release_cook = threading.Event()
    cook_pids = Queue()
    delete_pids = Queue()

    def cooking_checkpoint(execute, sql, params, many, context):
        result = execute(sql, params, many, context)
        if (
            'FROM "foods_cupboarditem"' in sql
            and "FOR UPDATE" in sql
            and not stock_locked.is_set()
        ):
            stock_locked.set()
            assert release_cook.wait(timeout=10)
        return result

    def deletion_checkpoint(execute, sql, params, many, context):
        result = execute(sql, params, many, context)
        if 'FROM "users_user"' in sql and "FOR " in sql:
            owner_locked.set()
        return result

    def cook():
        try:
            cook_pids.put(_connection_pid())
            with connection.execute_wrapper(cooking_checkpoint):
                return CupboardItem.objects.create(
                    owner_id=owner.pk,
                    food_id=recipe.pk,
                    purchased_at=timezone.now(),
                ).pk
        finally:
            connections.close_all()

    def delete():
        try:
            delete_pids.put(_connection_pid())
            with connection.execute_wrapper(deletion_checkpoint):
                if bulk:
                    type(root).objects.filter(pk=root.pk).delete()
                else:
                    type(root).objects.get(pk=root.pk).delete()
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        cooking = pool.submit(cook)
        try:
            assert stock_locked.wait(timeout=10)
            deleting = pool.submit(delete)
            cook_pid = cook_pids.get(timeout=10)
            delete_pid = delete_pids.get(timeout=10)
            assert cook_pid != delete_pid
            assert owner_locked.wait(timeout=10)
            _wait_for_blocker(delete_pid, cook_pid)
        finally:
            release_cook.set()
        cooked_id = cooking.result(timeout=20)
        deleting.result(timeout=20)

    assert CupboardItem.objects.filter(pk=cooked_id, owner=owner).exists()
    assert not Day.objects.filter(pk=day.pk).exists()
    assert not Intake.objects.filter(pk=intake.pk).exists()
    assert not Exercise.objects.filter(pk=exercise.pk).exists()
    stock.refresh_from_db()
    assert stock.manual_consumed_perc == Decimal("5")
    assert stock.consumed_perc == Decimal("15")
    assert CupboardItemConsumption.objects.filter(item=stock).count() == 1
    imported.refresh_from_db()
    assert not imported.is_active
    assert imported.exercise_id is None
    assert (imported.start_time, imported.end_time) == interval


@pytest.mark.parametrize("delete_owner", [False, True])
def test_owner_lock_still_blocks_writers_and_user_deletion(
    user_factory, delete_owner
):
    """FK-compatible owner locks remain exclusive to writers and user DELETE."""
    user = user_factory()
    owner_locked = threading.Event()
    release_owner = threading.Event()
    holder_pids = Queue()
    contender_pids = Queue()

    def hold_owner():
        try:
            holder_pids.put(_connection_pid())
            with transaction.atomic():
                lock_plan_owner(using="default", user_id=user.pk)
                owner_locked.set()
                assert release_owner.wait(timeout=10)
                assert User.objects.filter(pk=user.pk).exists()
        finally:
            connections.close_all()

    def compete():
        try:
            contender_pids.put(_connection_pid())
            with transaction.atomic():
                if delete_owner:
                    User.objects.get(pk=user.pk).delete()
                else:
                    lock_plan_owner(using="default", user_id=user.pk)
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        holder = pool.submit(hold_owner)
        try:
            assert owner_locked.wait(timeout=10)
            contender = pool.submit(compete)
            holder_pid = holder_pids.get(timeout=10)
            contender_pid = contender_pids.get(timeout=10)
            assert holder_pid != contender_pid
            _wait_for_blocker(contender_pid, holder_pid)
            assert not contender.done()
        finally:
            release_owner.set()
        holder.result(timeout=20)
        contender.result(timeout=20)
    assert User.objects.filter(pk=user.pk).exists() is not delete_owner


@pytest.mark.parametrize("writer", ["manual_log", "bulk_delete"])
def test_other_writers_can_commit_between_step_records(
    user, client, week_plan_factory, intake_factory, mocker, writer
):
    """Release the first plan before importing a missing day or a lower plan PK."""
    # pylint: disable=too-many-locals,too-many-arguments,too-many-positional-arguments
    today = timezone.localdate()
    low = week_plan_factory(
        user=user, start_date=today - datetime.timedelta(days=13)
    )
    high = week_plan_factory(
        user=user, start_date=today - datetime.timedelta(days=6)
    )
    first = high.days.get(day_num=1)
    second = (low if writer == "bulk_delete" else high).days.get(day_num=2)
    dates = [first.day, second.day]
    if writer == "manual_log":
        second.delete()
    else:
        intake_factory(day=first)
        intake_factory(day=second)
    token, _device = HealthSyncDevice.issue(user, "Phone")

    def compete():
        try:
            _connection_pid()
            if writer == "bulk_delete":
                Intake.objects.filter(day__plan__in=[low, high]).delete()
            else:
                info = SimpleNamespace(
                    context=SimpleNamespace(request=SimpleNamespace(user=user))
                )
                ExerciseMutation().create_exercise(
                    info, type="walk", kcals=5, day_date=first.day.isoformat()
                )
        finally:
            connections.close_all()

    parse = views.parse_records

    def interleave(payload):
        parsed = parse(payload)
        yield parsed[0]
        # The real importer has left record one's atomic block at this point.
        with ThreadPoolExecutor(max_workers=1) as pool:
            pool.submit(compete).result(timeout=15)
        yield parsed[1]

    mocker.patch.object(views, "parse_records", interleave)
    records = [
        {
            "date": day.isoformat(),
            "steps": 42,
            "observed_at": timezone.now().isoformat(),
        }
        for day in dates
    ]
    response = post_json(
        client, "/api/health-sync/steps/", {"records": records}, token
    )
    assert response.status_code == 200
    assert response.json()["summary"]["created"] == 2
    assert not Intake.objects.filter(day__plan__in=[low, high]).exists()
    assert Exercise.objects.filter(day=first).exists() == (
        writer == "manual_log"
    )
