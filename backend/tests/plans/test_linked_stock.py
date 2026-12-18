"""Keep shared food logs linked to the owner of their purchase."""

from datetime import timedelta

import pytest
from django.core.exceptions import ValidationError

from apps.plans.models import Intake


@pytest.fixture
def linked_intake(day, food_product_factory, cupboard_item_factory):
    """Log a shared serving against the original owner's stock."""
    product = food_product_factory()
    cupboard_item_factory(food=product, owner=day.plan.user)
    serving = product.servings.get(serving_size=100, serving_unit="g")
    return Intake.objects.create(day=day, food=serving, meal="lunch")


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
