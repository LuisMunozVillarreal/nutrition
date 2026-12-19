"""Keep shared food logs linked to the owner of their purchase."""

from datetime import timedelta

import pytest
from django.contrib import admin
from django.contrib.admin.models import LogEntry
from django.core.exceptions import ValidationError
from django.urls import reverse

from apps.foods.models import CupboardItem, CupboardItemConsumption
from apps.measurements.models import Measurement
from apps.plans.admin.intake import IntakeAdmin
from apps.plans.models import Day, Intake, WeekPlan

UPDATE = """
    mutation Update($id: ID!) {
        updateIntake(id: $id, meal: "dinner", numServings: 2) { id }
    }
"""
DELETE_WEEK = "mutation Delete($id: ID!) { deleteWeekPlan(id: $id) }"


def _mutate(client, user, query, pk):
    client.force_login(user)
    response = client.post(
        "/graphql/",
        {"query": query, "variables": {"id": str(pk)}},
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
        )
    ]


@pytest.fixture
def linked_intake(day, food_product_factory, cupboard_item_factory):
    """Log a shared serving against the original owner's stock."""
    product = food_product_factory()
    cupboard_item_factory(food=product, owner=day.plan.user)
    serving = product.servings.get(serving_size=100, serving_unit="g")
    return Intake.objects.create(day=day, food=serving, meal="lunch")


@pytest.fixture
def transferred_log(linked_intake, user_factory, cupboard_item_factory):
    """Leave a historical purchase linked after a week changed accounts."""
    user = user_factory()
    WeekPlan.objects.filter(pk=linked_intake.day.plan_id).update(user=user)
    cupboard_item_factory(food=linked_intake.food.food, owner=user)
    return linked_intake, user


def test_graphql_update_rejects_transferred_purchase(client, transferred_log):
    """An ordinary web edit cannot replace somebody else's consumption."""
    intake, user = transferred_log
    before = _snapshot()
    result = _mutate(client, user, UPDATE, intake.pk)
    assert result["data"] is None
    assert "Cupboard item not found" in result["errors"][0]["message"]
    assert _snapshot() == before


def test_move_cannot_use_destination_to_authorize_source(
    transferred_log, week_plan_factory
):
    """Moving back to the purchase owner must not mask the bad source."""
    intake, _ = transferred_log
    destination = week_plan_factory(user=intake.day.plan.user).days.first()
    before = _snapshot()
    intake.day = destination
    intake.food = None
    with pytest.raises(ValidationError, match="Cupboard item not found"):
        intake.save()
    assert _snapshot() == before


def test_graphql_update_owned_purchase(client, linked_intake):
    """The ordinary update still replaces a valid consumption."""
    purchase = linked_intake.cupboard_item_consumption.item
    result = _mutate(
        client, linked_intake.day.plan.user, UPDATE, linked_intake.pk
    )
    assert result == {"data": {"updateIntake": {"id": str(linked_intake.pk)}}}
    assert purchase.consumptions.get().consumed_amount == 200


def test_graphql_delete_transferred_week(client, transferred_log):
    """A calendar cascade must not restore another owner's purchase."""
    intake, user = transferred_log
    before = _snapshot()
    result = _mutate(client, user, DELETE_WEEK, intake.day.plan_id)
    assert result["data"] is None
    assert "Cupboard item not found" in result["errors"][0]["message"]
    assert _snapshot() == before


def test_graphql_delete_owned_week(client, linked_intake):
    """An owned week and its links can still be deleted together."""
    plan = linked_intake.day.plan
    purchase = linked_intake.cupboard_item_consumption.item
    assert _mutate(client, plan.user, DELETE_WEEK, plan.pk) == {
        "data": {"deleteWeekPlan": True}
    }
    assert not WeekPlan.objects.filter(pk=plan.pk).exists()
    purchase.refresh_from_db()
    assert not purchase.consumptions.exists()
    assert purchase.consumed_perc == 0


@pytest.mark.parametrize("model", [Intake, Day, WeekPlan, Measurement])
@pytest.mark.parametrize("bulk", [False, True])
def test_delete_rejects_transferred_link(transferred_log, model, bulk):
    """Guard every calendar root under both kinds of collector origin."""
    intake, _ = transferred_log
    Intake.objects.create(day=intake.day, meal="snack", food=intake.food)
    before = _snapshot()
    with pytest.raises(ValidationError, match="Cupboard item not found"):
        if bulk:
            model.objects.all().delete()
        else:
            model.objects.order_by("pk").first().delete()
    assert _snapshot() == before


@pytest.mark.parametrize("root", ["serving", "purchase", "account"])
def test_non_calendar_cascade_preserved(transferred_log, root):
    """Inventory and account maintenance are not calendar edits."""
    intake, _ = transferred_log
    purchase = intake.cupboard_item_consumption.item
    target = {
        "serving": intake.food,
        "purchase": purchase,
        "account": purchase.owner,
    }[root]
    target.delete()
    assert not CupboardItemConsumption.objects.exists()


def _confirm_delete(client, target, bulk, *others):
    name = f"admin:{target._meta.app_label}_{target._meta.model_name}"
    if bulk:
        return client.post(
            reverse(f"{name}_changelist"),
            {
                "action": "delete_selected",
                "post": "yes",
                "_selected_action": [target.pk, *others],
            },
        )
    return client.post(
        reverse(f"{name}_delete", args=[target.pk]), {"post": "yes"}
    )


@pytest.mark.parametrize("bulk", [False, True])
@pytest.mark.parametrize("unowned", [False, True])
def test_admin_denies_bad_stock(
    logged_in_admin_client, transferred_log, bulk, unowned
):
    """Do not log or perform any part of a rejected confirmation."""
    intake, _ = transferred_log
    if unowned:
        CupboardItem.objects.filter(consumptions__intake=intake).update(
            owner=None
        )
    other = Intake.objects.create(
        day=intake.day, meal="snack", food=intake.food
    )
    before = _snapshot()
    response = _confirm_delete(logged_in_admin_client, intake, bulk, other.pk)
    assert response.status_code == 403
    assert _snapshot() == before
    assert not LogEntry.objects.exists()


@pytest.mark.parametrize("bulk", [False, True])
@pytest.mark.parametrize("model", [Day, WeekPlan, Measurement])
def test_admin_denies_calendar_cascade(
    logged_in_admin_client, transferred_log, bulk, model
):
    """A parent confirmation cannot bypass an intake deletion denial."""
    intake, _ = transferred_log
    day = intake.day
    target = {Day: day, WeekPlan: day.plan, Measurement: day.plan.measurement}
    before = _snapshot()
    response = _confirm_delete(logged_in_admin_client, target[model], bulk)
    assert response.status_code == 403
    assert _snapshot() == before
    assert not LogEntry.objects.exists()


@pytest.mark.parametrize("bulk", [False, True])
def test_admin_owned_stock(logged_in_admin_client, linked_intake, bulk):
    """Valid confirmations restore exactly the linked stock."""
    purchase = linked_intake.cupboard_item_consumption.item
    response = _confirm_delete(logged_in_admin_client, linked_intake, bulk)
    assert response.status_code == 302
    assert LogEntry.objects.get(object_id=str(linked_intake.pk)).is_deletion()
    assert not Intake.objects.filter(pk=linked_intake.pk).exists()
    purchase.refresh_from_db()
    assert purchase.consumed_perc == 0
    assert not purchase.consumptions.exists()


def test_admin_account_cascade(logged_in_admin_client, transferred_log):
    """The purchase owner's account may still be deleted by an admin."""
    intake, _ = transferred_log
    owner = intake.cupboard_item_consumption.item.owner
    response = _confirm_delete(logged_in_admin_client, owner, False)
    assert response.status_code == 302
    assert not CupboardItemConsumption.objects.exists()


def test_admin_denies_after_permission_check(
    logged_in_admin_client, linked_intake, monkeypatch
):
    """Recheck stock under locks even after the deletion preview allowed it."""
    delete = IntakeAdmin.delete_model

    def lose_owner(admin, request, obj):
        CupboardItem.objects.filter(consumptions__intake=obj).update(
            owner=None
        )
        delete(admin, request, obj)

    monkeypatch.setattr(IntakeAdmin, "delete_model", lose_owner)
    before = _snapshot()
    response = _confirm_delete(logged_in_admin_client, linked_intake, False)
    assert response.status_code == 403
    assert _snapshot() == before
    assert not LogEntry.objects.exists()


@pytest.mark.parametrize("model", [Intake, Day, WeekPlan, Measurement])
def test_bulk_denial_rolls_back_audit(
    logged_in_admin_client, linked_intake, monkeypatch, model
):
    """Roll back the admin log if a stock mismatch emerges after preview."""
    day = linked_intake.day
    roots = (linked_intake, day, day.plan, day.plan.measurement)
    root = next(obj for obj in roots if isinstance(obj, model))
    model_admin = admin.site.get_model_admin(model)
    delete = model_admin.delete_queryset

    def lose_owner(request, queryset):
        assert LogEntry.objects.filter(object_id=str(root.pk)).exists()
        CupboardItem.objects.filter(consumptions__intake=linked_intake).update(
            owner=None
        )
        delete(request, queryset)

    monkeypatch.setattr(model_admin, "delete_queryset", lose_owner)
    before = _snapshot()
    response = _confirm_delete(logged_in_admin_client, root, True)
    assert response.status_code == 403
    assert not LogEntry.objects.exists()
    assert _snapshot() == before


@pytest.mark.parametrize("field", ["user", "plan"])
@pytest.mark.parametrize("save", [False, True])
def test_linked_intake_blocks_calendar_transfer(
    linked_intake, week_plan_factory, user_factory, field, save
):
    """Reject owner changes in form validation and under calendar locks."""
    day = linked_intake.day
    original = day.plan
    purchase = linked_intake.cupboard_item_consumption.item
    if field == "user":
        parent = day.plan
        parent.user = user_factory()
    else:
        parent = day
        target = week_plan_factory()
        target.days.get(day_num=day.day_num).delete()
        parent.plan = target
    with pytest.raises(ValidationError) as error:
        if save:
            parent.save(update_fields=[field])
        else:
            parent.clean()
    assert field in error.value.message_dict
    day.refresh_from_db()
    assert day.plan == original
    assert day.plan.user_id == purchase.owner_id
    assert purchase.consumptions.get().intake == linked_intake


def test_linked_intake_allows_same_owner_move(
    linked_intake, week_plan_factory
):
    """A move within the account must preserve the original purchase."""
    day = linked_intake.day
    purchase = linked_intake.cupboard_item_consumption.item
    target = week_plan_factory(
        user=day.plan.user, start_date=day.day + timedelta(days=7)
    )
    target.days.get(day_num=day.day_num).delete()
    day.plan = target
    day.save(update_fields=["plan"])
    target.clean()
    target.save(update_fields=["user"])
    linked_intake.refresh_from_db()
    assert linked_intake.day.plan == target
    assert linked_intake.cupboard_item_consumption.item == purchase
