"""Protect historical diary links to other accounts' purchases."""

from datetime import timedelta
from decimal import Decimal

import pytest
from django.core.cache import cache

from apps.foods import cupboard_locks
from apps.health_sync.diary_writes import _entry_day
from apps.health_sync.models import DiaryMutation
from apps.plans.models import Intake, WeekPlan
from tests.health_sync.test_diary import _change, _save, _send, _tokens

pytestmark = pytest.mark.django_db


@pytest.fixture(autouse=True)
def limits():
    """Isolate diary request limits between accounts."""
    cache.clear()
    yield
    cache.clear()


@pytest.fixture
def transferred_log(
    client, day, user_factory, food_product_factory, cupboard_item_factory
):
    """Reproduce an old week transfer that bypassed calendar validation."""
    product = food_product_factory()
    original = cupboard_item_factory(food=product, owner=day.plan.user)
    serving = product.servings.get(serving_size=100, serving_unit="g")
    item = Intake.objects.create(day=day, food=serving, meal="lunch")
    user = user_factory()
    WeekPlan.objects.filter(pk=day.plan_id).update(user=user)
    current = cupboard_item_factory(food=product, owner=user)
    token = _tokens(client, user)["access_token"]
    return user, token, item, original, current


@pytest.mark.parametrize("operation", ["edit", "move", "copy", "delete"])
def test_reject_foreign_purchase_history(client, transferred_log, operation):
    """Neither the source purchase nor a new one can be used on mismatch."""
    user, token, item, original, current = transferred_log
    revision = item.updated_at.isoformat()
    reference = {"id": str(item.pk), "revision": revision}
    if operation == "delete":
        change = _change(user, "delete", entry=reference)
    elif operation == "copy":
        change = _save(user, sourceId=str(item.pk), sourceRevision=revision)
    elif operation == "move":
        change = _save(user, **reference, quantity=1, date="2023-01-10")
    else:
        change = _save(user, **reference, quantity=2)

    result = _send(client, token, change)
    assert result.status_code == 400
    assert result.json() == {"error": "Invalid diary request"}
    assert not DiaryMutation.objects.exists()
    assert Intake.objects.get().updated_at == item.updated_at
    original.refresh_from_db()
    assert original.consumptions.get().consumed_amount == 100
    assert original.consumed_perc == Decimal("31.25")
    assert not current.consumptions.exists()


@pytest.fixture
def unlinked_log(
    day,
    week_plan_factory,
    user_factory,
    food_product_factory,
    cupboard_item_factory,
):
    """Log a shared food before either owner buys stock."""
    user = day.plan.user
    destination = week_plan_factory(
        user=user,
        measurement=day.plan.measurement,
        start_date=day.day + timedelta(weeks=1),
    )
    product = food_product_factory()
    serving = product.servings.get(serving_size=100, serving_unit="g")
    item = Intake.objects.create(day=day, food=serving, meal="lunch")
    original = cupboard_item_factory(food=product, owner=user)
    other = cupboard_item_factory(food=product, owner=user_factory())
    return item, destination, original, other


@pytest.mark.parametrize("operation", ["copy", "move", "new"])
def test_reject_destination_transferred_after_lookup(
    client, unlinked_log, operation, mocker
):
    """Reject a week transferred between day lookup and aggregate locking."""
    item, destination, original, other = unlinked_log
    token = _tokens(client, original.owner)["access_token"]
    revision = item.updated_at.isoformat()
    if operation == "copy":
        reference = {"sourceId": str(item.pk), "sourceRevision": revision}
    elif operation == "move":
        reference = {"id": str(item.pk), "revision": revision}
    else:
        reference = {"food": {"id": str(item.food_id)}}
    change = _save(
        original.owner, date=destination.start_date.isoformat(), **reference
    )

    def transfer_after_lookup(*args, **kwargs):
        day = _entry_day(*args, **kwargs)
        assert day.plan_id == destination.pk
        WeekPlan.objects.filter(pk=destination.pk).update(user=other.owner)
        return day

    mocker.patch(
        "apps.health_sync.diary_writes._entry_day", transfer_after_lookup
    )
    result = _send(client, token, change)
    assert result.status_code == 409
    assert result.json() == {
        "error": "Diary changed. Refresh and review this change."
    }
    assert not DiaryMutation.objects.exists()
    assert Intake.objects.values_list("pk", "day_id", "updated_at").get() == (
        item.pk,
        item.day_id,
        item.updated_at,
    )
    for stock in (original, other):
        stock.refresh_from_db()
        assert stock.consumed_perc == 0
        assert not stock.consumptions.exists()


def test_copy_locks_finished_source_and_destination_together(
    client, day, food_product_factory, cupboard_item_factory, mocker
):
    """Use one ordered lock set even when the source has the larger key."""
    user = day.plan.user
    token = _tokens(client, user)["access_token"]
    product = food_product_factory()
    destination = cupboard_item_factory(
        food=product, owner=user, consumed_perc=100
    )
    source = cupboard_item_factory(food=product, owner=user)
    item = Intake.objects.create(
        day=day,
        food=product.servings.get(serving_size=100, serving_unit="g"),
        meal="lunch",
        num_servings=Decimal("3.2"),
    )
    source.refresh_from_db()
    assert source.finished
    destination.consumed_perc = 0
    destination.save()
    copy = _save(
        user, sourceId=str(item.pk), sourceRevision=item.updated_at.isoformat()
    )
    lock = mocker.spy(cupboard_locks, "lock_cupboard_items")
    result = _send(client, token, copy)
    assert result.status_code == 200
    lock.assert_called_once()
    assert list(lock.spy_return.items_by_pk) == [destination.pk, source.pk]
    assert destination.consumptions.get().consumed_amount == 200
    delete = _change(user, "delete", entry=result.json())
    assert _send(client, token, delete).status_code == 200
    assert not destination.consumptions.exists()
    assert source.consumptions.get().intake == item
