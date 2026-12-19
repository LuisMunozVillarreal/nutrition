"""Authorize the entire calendar cascade for deleteMeasurement."""

from datetime import timedelta

import pytest
from django.db import connection
from django.db.models import QuerySet
from django.test.utils import CaptureQueriesContext
from django.utils import timezone

from apps.exercises.models import Exercise
from apps.foods.models import CupboardItem, CupboardItemConsumption
from apps.health_sync.models import ActivityImport
from apps.measurements.models import Measurement
from apps.plans.models import Day, Intake, WeekPlan

DELETE = "mutation Delete($id: ID!) { deleteMeasurement(id: $id) }"


def _delete(client, measurement):
    response = client.post(
        "/graphql/",
        {"query": DELETE, "variables": {"id": str(measurement.pk)}},
        content_type="application/json",
    )
    assert response.status_code == 200
    return response.json()


def _snapshot():
    return [
        list(model.objects.order_by("pk").values())
        for model in (
            Measurement,
            WeekPlan,
            Day,
            Intake,
            CupboardItem,
            CupboardItemConsumption,
            Exercise,
            ActivityImport,
        )
    ]


def _assert_denied(result, before):
    assert result["data"] is None
    assert [error["message"] for error in result["errors"]] == [
        "Measurement not found"
    ]
    assert _snapshot() == before


@pytest.fixture
def owned_week(client, measurement, week_plan_factory):
    """Sign in the owner of both the measurement and its first week."""
    client.force_login(measurement.user)
    return week_plan_factory(user=measurement.user, measurement=measurement)


@pytest.fixture
def second_week(owned_week, week_plan_factory):
    """Keep an owned week first in lock order for the same measurement."""
    return week_plan_factory(
        user=owned_week.user,
        measurement=owned_week.measurement,
        start_date=owned_week.start_date + timedelta(weeks=1),
    )


@pytest.fixture
def transferred_week(second_week, user_factory):
    """Transfer an empty week without changing its measurement."""
    second_week.user = user_factory()
    second_week.save(update_fields=["user"])
    return second_week


def test_transferred_week_preserves_stock_and_imports(
    client,
    transferred_week,
    food_product_factory,
    cupboard_item_factory,
    exercise_factory,
):
    """The new owner's purchases and imported exercises are off limits."""
    day = transferred_week.days.first()
    product = food_product_factory()
    purchase = cupboard_item_factory(food=product, owner=transferred_week.user)
    serving = product.servings.get(serving_size=100, serving_unit="g")
    intake = Intake.objects.create(day=day, food=serving, meal="lunch")
    assert purchase.consumptions.get(intake=intake).consumed_amount == 100
    ActivityImport.objects.create(
        user=transferred_week.user,
        exercise=exercise_factory(day=day),
        source_record_id="transferred-week",
        source_modified_at=timezone.now(),
    )
    before = _snapshot()
    with CaptureQueriesContext(connection) as queries:
        result = _delete(client, transferred_week.measurement)
    _assert_denied(result, before)
    assert not any(
        query["sql"].startswith(("UPDATE", "DELETE")) for query in queries
    )


@pytest.mark.parametrize("model", [Measurement, WeekPlan])
def test_recheck_owner_at_lock(
    client, owned_week, user_factory, model, monkeypatch
):
    """A transfer after discovery invalidates the caller's earlier lookup."""
    measurement = owned_week.measurement
    target = measurement if model is Measurement else owned_week
    other = user_factory()
    before = _snapshot()
    lock = QuerySet.select_for_update
    transferred = False

    def transfer_before_lock(queryset, *args, **kwargs):
        nonlocal transferred
        if queryset.model is model and not transferred:
            transferred = True
            model.objects.filter(pk=target.pk).update(user=other)
        return lock(queryset, *args, **kwargs)

    monkeypatch.setattr(QuerySet, "select_for_update", transfer_before_lock)
    result = _delete(client, measurement)
    assert transferred
    _assert_denied(result, before)


def test_delete_owned_weeks(client, second_week):
    """The measurement owner can still remove multiple owned weeks."""
    measurement = second_week.measurement
    result = _delete(client, measurement)
    assert result == {"data": {"deleteMeasurement": True}}
    assert not Measurement.objects.filter(pk=measurement.pk).exists()
    assert not WeekPlan.objects.filter(measurement=measurement).exists()
    assert not Day.objects.exists()
