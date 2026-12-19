"""Exercise GraphQL intake ownership changes between lookup and locking."""

from datetime import timedelta

import pytest

from apps.foods.models import CupboardItem, CupboardItemConsumption
from apps.plans.models import Day, Intake, WeekPlan
from apps.plans.models.intake import IntakeQuerySet

UPDATE = """
    mutation Update($id: ID!) {
        updateIntake(id: $id, meal: "dinner", numServings: 2) { id }
    }
"""
DELETE = "mutation Delete($id: ID!) { deleteIntake(id: $id) }"


def _snapshot():
    return [
        list(model.objects.order_by("pk").values())
        for model in (
            WeekPlan,
            Day,
            Intake,
            CupboardItem,
            CupboardItemConsumption,
        )
    ]


def _mutate(client, monkeypatch, intake, query, change):
    client.force_login(intake.day.plan.user)
    get = IntakeQuerySet.get

    def interleave(items, *args, **kwargs):
        result = get(items, *args, **kwargs)
        monkeypatch.setattr(IntakeQuerySet, "get", get)
        assert not items.query.select_for_update
        change()
        return result

    monkeypatch.setattr(IntakeQuerySet, "get", interleave)
    response = client.post(
        "/graphql/",
        {"query": query, "variables": {"id": str(intake.pk)}},
        content_type="application/json",
    )
    assert response.status_code == 200
    return response.json()


@pytest.fixture(params=["intake", "plan"])
def transfer_case(
    request,
    day,
    week_plan_factory,
    food_product_factory,
    cupboard_item_factory,
):
    """Prepare an intake and a transfer that leaves the purchase consistent."""
    destination = week_plan_factory(
        start_date=day.plan.start_date + timedelta(weeks=1)
    )
    recipient = destination.user
    assert recipient != day.plan.user
    product = food_product_factory()
    purchase = cupboard_item_factory(food=product, owner=day.plan.user)
    serving = product.servings.get(serving_size=100, serving_unit="g")
    intake = Intake.objects.create(day=day, food=serving, meal="lunch")
    assert purchase.consumptions.get().intake_id == intake.pk

    def change_owner():
        if request.param == "intake":
            cupboard_item_factory(food=product, owner=recipient)
            intake.day = destination.days.first()
            intake.save()
        else:
            WeekPlan.objects.filter(pk=day.plan_id).update(user=recipient)
            CupboardItem.objects.filter(pk=purchase.pk).update(owner=recipient)
        link = CupboardItemConsumption.objects.get(intake=intake)
        assert link.intake.day.plan.user_id == recipient.pk
        assert link.item.owner_id == recipient.pk

    return intake, change_owner


@pytest.mark.parametrize("query", [UPDATE, DELETE], ids=["update", "delete"])
def test_mutation_rechecks_owner_with_matching_stock(
    client, monkeypatch, transfer_case, query
):
    """The caller loses access even when stock matches the new owner."""
    intake, transfer = transfer_case
    transferred = None

    def change_owner():
        nonlocal transferred
        transfer()
        transferred = _snapshot()

    result = _mutate(client, monkeypatch, intake, query, change_owner)
    assert transferred is not None
    assert result["data"] is None
    assert [e["message"] for e in result["errors"]] == ["Intake not found"]
    assert _snapshot() == transferred


def test_update_preserves_concurrent_notes(client, monkeypatch, day):
    """A still-authorized edit must save the fresh row, not the lookup copy."""
    intake = Intake.objects.create(day=day, meal="lunch")

    def edit_notes():
        Intake.objects.filter(pk=intake.pk).update(notes="new notes")

    result = _mutate(client, monkeypatch, intake, UPDATE, edit_notes)
    assert result == {"data": {"updateIntake": {"id": str(intake.pk)}}}
    intake.refresh_from_db()
    assert intake.notes == "new notes"
    assert intake.meal == "dinner"
