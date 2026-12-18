"""Protect private labels at intake write and suggestion boundaries."""

from types import SimpleNamespace

import pytest
from django.core.exceptions import ValidationError
from django.urls import reverse

from apps.foods.models import PersonalFood, Serving
from apps.plans.models import Intake
from apps.plans.schema import PlanQuery


def _private(owner):
    food = PersonalFood.objects.create(
        owner=owner,
        name="Private label",
        serving_label="Slice",
        energy_kcal=50,
    )
    return Serving.objects.create(food=food)


def test_intake_checks_persisted_serving_and_locked_day(
    day, user_factory, food
):
    """Cached relations cannot authorize a private intake for another user."""
    user = user_factory()
    assert user != day.plan.user
    private = _private(user)
    private.food = food
    day.plan.user = user
    with pytest.raises(ValidationError, match="Serving not found"):
        Intake.objects.create(day=day, food=private, meal="lunch")
    assert not day.intakes.exists()
    day.refresh_from_db()
    assert day.energy_kcal == 0


def test_private_intake_can_move_only_within_owner(day, day_factory):
    """Allow legitimate edits and moves, but reject another user's day."""
    other = day_factory()
    private = _private(day.plan.user)
    intake = Intake.objects.create(day=day, food=private, meal="lunch")
    target = day.plan.days.get(day_num=2)
    intake.day = target
    intake.num_servings = 2
    intake.save()
    intake.day = other
    with pytest.raises(ValidationError, match="Serving not found"):
        intake.save(preserve_nutrients=True)
    intake.refresh_from_db()
    assert intake.day == target
    assert intake.energy_kcal == 100
    assert not other.intakes.exists()


@pytest.mark.parametrize("field", ["food", "food_id", "day", "day_id"])
def test_partial_update_checks_persisted_pair(
    day, day_factory, field, serving
):
    """An omitted field cannot disguise the destination or retained label."""
    other = day_factory()
    private = _private(day.plan.user)
    if field.startswith("food"):
        intake = Intake.objects.create(day=other, food=serving, meal="lunch")
        intake.day = day
        intake.food = private
    else:
        intake = Intake.objects.create(day=day, food=private, meal="lunch")
        intake.day = other
        intake.food = serving
    with pytest.raises(ValidationError, match="Serving not found"):
        intake.save(update_fields=[field])
    intake.refresh_from_db()
    assert (intake.day, intake.food) in ((day, private), (other, serving))


def test_most_used_filters_inaccessible_history_before_ranking(
    day, user_factory, serving_factory
):
    """Legacy invalid rows cannot expose labels or crowd out valid choices."""
    visible = [_private(day.plan.user), serving_factory(), serving_factory()]
    for serving in visible:
        Intake.objects.create(day=day, food=serving, meal="lunch")
    foreign = _private(user_factory())
    for _ in range(2):
        legacy = Intake.objects.create(day=day, meal="lunch")
        Intake.objects.filter(pk=legacy.pk).update(food=foreign)
    info = SimpleNamespace(context=SimpleNamespace(user=day.plan.user))
    results = PlanQuery().most_used_foods(info)
    assert {item.serving_id for item in results} == {
        str(s.pk) for s in visible
    }


def test_intake_admin_choices(logged_in_admin_client, day, serving):
    """Autocomplete and posted choices must not expose a foreign label."""
    foreign = _private(day.plan.user)
    Intake.objects.create(day=day, food=foreign, meal="lunch")
    response = logged_in_admin_client.get(
        reverse("admin:autocomplete"),
        {"app_label": "plans", "model_name": "intake", "field_name": "food"},
    )
    choices = {item["id"] for item in response.json()["results"]}
    assert str(serving.pk) in choices
    assert str(foreign.pk) not in choices
    add = logged_in_admin_client.get(reverse("admin:plans_intake_add"))
    edit = logged_in_admin_client.get(
        reverse("admin:plans_day_change", args=[day.pk])
    )
    inline = edit.context["inline_admin_formsets"][0].formset
    assert not inline.initial_forms
    assert b"Private label" not in edit.content
    for form in (add.context["adminform"].form, inline.empty_form):
        field = form.fields["food"]
        assert field.clean(serving.pk) == serving
        with pytest.raises(ValidationError):
            field.clean(foreign.pk)


def test_admin_checks_destination_day(
    logged_in_admin_client, admin_user, day, day_factory
):
    """An admin may log their own label only on their own plan."""
    private = _private(admin_user)
    own_day = day_factory(plan__user=admin_user)
    url = reverse("admin:plans_intake_add")
    data = {
        "day": day.pk,
        "meal": "lunch",
        "food": private.pk,
        "num_servings": 1,
        "pictures-TOTAL_FORMS": 0,
        "pictures-INITIAL_FORMS": 0,
        "_save": "Save",
    }
    result = logged_in_admin_client.post(url, data)
    assert result.status_code == 200
    assert "food" in result.context["adminform"].form.errors
    assert not day.intakes.exists()
    result = logged_in_admin_client.post(url, {**data, "day": own_day.pk})
    assert result.status_code == 302
    assert own_day.intakes.get().food == private


@pytest.mark.parametrize("parent", ["day", "serving"])
def test_admin_inline_rejects_cross_owner_pair(
    logged_in_admin_client, admin_user, day, parent
):
    """Both inline directions reject a mismatched day before save."""
    private = _private(admin_user)
    if parent == "day":
        obj, view = day, "admin:plans_day_change"
    else:
        obj, view = private, "admin:foods_serving_change"
    response = logged_in_admin_client.get(reverse(view, args=[obj.pk]))
    inline = response.context["inline_admin_formsets"][0].formset
    bound = type(inline)(
        instance=obj,
        data={
            "intakes-TOTAL_FORMS": 1,
            "intakes-INITIAL_FORMS": 0,
            "intakes-0-day": str(day.pk),
            "intakes-0-food": str(private.pk),
            "intakes-0-num_servings": 1,
            "intakes-0-meal": "lunch",
        },
    )
    assert not bound.is_valid()
    assert "food" in bound.errors[0]
