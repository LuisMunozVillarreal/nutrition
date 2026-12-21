"""Protect private labels at intake write and suggestion boundaries."""

from datetime import timedelta
from types import SimpleNamespace

import pytest
from django.core.exceptions import ValidationError
from django.db.models import QuerySet
from django.db.models.signals import pre_save
from django.urls import reverse

from apps.foods.models import PersonalFood, Serving
from apps.plans.models import Day, Intake, WeekPlan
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


@pytest.mark.parametrize("field", ["user", "user_id", "plan", "plan_id"])
def test_existing_private_intake_blocks_calendar_transfer(
    day, week_plan_factory, user_factory, field, mocker
):
    """Check persisted intake ownership even with stale destination caches."""
    source = day.plan
    private = _private(source.user)
    intake = Intake.objects.create(day=day, food=private, meal="lunch")
    if field.startswith("user"):
        parent = WeekPlan.objects.get(pk=source.pk)
        parent.user = user_factory()
    else:
        parent = day
        target = week_plan_factory()
        target.days.get(day_num=day.day_num).delete()
        target.user = source.user
        parent.plan = target
    locked = []
    fetch = QuerySet._fetch_all  # pylint: disable=protected-access
    exists = QuerySet.exists

    def record_locks(queryset):
        fetch(queryset)
        if queryset.query.select_for_update:
            locked.append(queryset.model)

    def check_locks(queryset):
        if queryset.model is Intake:
            assert locked == ([WeekPlan, Day] if parent is day else [WeekPlan])
        return exists(queryset)

    mocker.patch.object(QuerySet, "_fetch_all", new=record_locks)
    mocker.patch.object(QuerySet, "exists", new=check_locks)
    with pytest.raises(ValidationError, match="Serving not found"):
        parent.save(update_fields=[field] if field.endswith("_id") else None)
    intake.refresh_from_db()
    assert intake.day.plan == source
    assert intake.day.plan.user == source.user
    assert intake.food == private


def test_new_calendar_forms_need_no_existing_owner(django_assert_num_queries):
    """New objects have no persisted entries to check."""
    with django_assert_num_queries(0):
        WeekPlan().clean()
        Day().clean()


def test_plan_edit_does_not_rewrite_a_concurrently_transferred_owner(
    day, user_factory
):
    """A transfer after the unchanged-owner read must survive the update."""
    plan = day.plan
    target = user_factory()

    def transfer(sender, instance, **kwargs):
        if instance is plan:
            moved = sender.objects.get(pk=plan.pk)
            moved.user = target
            moved.save(update_fields=["user"])
            Intake.objects.create(day=day, food=_private(target), meal="lunch")

    pre_save.connect(transfer, sender=WeekPlan)
    try:
        plan.deficit = 250
        plan.save()
    finally:
        pre_save.disconnect(transfer, sender=WeekPlan)
    plan.refresh_from_db()
    assert plan.user == target
    assert plan.deficit == 250
    assert day.intakes.get().food.food.personalfood.owner == target


def test_private_day_allows_same_owner_move_and_partial_edits(
    day, week_plan_factory, user_factory
):
    """Ignore unwritten relation edits and accept another plan of the owner."""
    owner = day.plan.user
    private = _private(owner)
    Intake.objects.create(day=day, food=private, meal="lunch")
    plan = day.plan
    plan.save(update_fields=["user"])
    plan.user = user_factory()
    plan.save(update_fields=["deficit"])
    day.plan = week_plan_factory()
    day.save(update_fields=["tracked"])
    day.refresh_from_db()
    assert day.plan.user == owner
    target = week_plan_factory(user=owner, start_date=day.day + timedelta(7))
    target.days.get(day_num=day.day_num).delete()
    day.plan = target
    day.save(update_fields=["plan"])
    day.refresh_from_db()
    assert day.plan == target
    assert day.intakes.get().food == private


def test_calendar_transfer_allows_manual_and_shared_intakes(
    day, week_plan_factory, user_factory, serving
):
    """Keep public and foodless entries movable across owners."""
    Intake.objects.create(day=day, food=serving, meal="lunch")
    Intake.objects.create(day=day, meal="snack", energy_kcal=10)
    owner = user_factory()
    day.plan.user = owner
    day.plan.save(update_fields=["user"])
    day.refresh_from_db()
    assert day.plan.user == owner
    target = week_plan_factory()
    target.days.get(day_num=day.day_num).delete()
    day.plan = target
    day.save()
    day.refresh_from_db()
    assert day.plan == target
    assert day.intakes.count() == 2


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


@pytest.mark.filterwarnings("ignore:Passing positional arguments to save")
def test_positional_partial_update_cannot_bypass_ownership(
    day, day_factory, serving
):
    """Positional update_fields must not validate a different day."""
    other = day_factory()
    intake = Intake.objects.create(day=other, food=serving, meal="lunch")
    intake.day = day
    intake.food = _private(day.plan.user)
    with pytest.raises(TypeError, match="keyword"):
        intake.save(False, False, None, ["food"])
    intake.refresh_from_db()
    assert (intake.day, intake.food) == (other, serving)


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


@pytest.mark.parametrize("parent", ["day", "weekplan"])
def test_admin_rejects_calendar_transfer_with_hidden_intake(
    logged_in_admin_client, day, admin_user, week_plan_factory, parent
):
    """A hidden intake must block the edit with a redacted form error."""
    source = day.plan
    private = _private(source.user)
    Intake.objects.create(day=day, food=private, meal="lunch")
    if parent == "day":
        target = week_plan_factory(user=admin_user)
        target.days.get(day_num=day.day_num).delete()
        obj, field = day, "plan"
        data = {"plan": target.pk, "deficit": day.deficit}
    else:
        obj, field = source, "user"
        data = {
            "user": admin_user.pk,
            "measurement": source.measurement_id,
            "start_date": source.start_date,
            "protein_g_kg": source.protein_g_kg,
            "fat_perc": source.fat_perc,
            "deficit": source.deficit,
        }
    url = reverse(f"admin:plans_{parent}_change", args=[obj.pk])
    for inline in logged_in_admin_client.get(url).context[
        "inline_admin_formsets"
    ]:
        data[f"{inline.formset.prefix}-TOTAL_FORMS"] = 0
        data[f"{inline.formset.prefix}-INITIAL_FORMS"] = 0
    response = logged_in_admin_client.post(url, {**data, "_save": "Save"})
    assert response.status_code == 200
    assert field in response.context["adminform"].form.errors
    assert b"Private label" not in response.content
    day.refresh_from_db()
    assert day.plan == source
    assert day.plan.user == source.user


@pytest.mark.parametrize("parent", ["day", "weekplan"])
def test_admin_cascade_preview_redacts_private_intake(
    logged_in_admin_client, day, parent, serving
):
    """The deletion collector renders intakes outside the admin queryset."""
    private = _private(day.plan.user)
    Intake.objects.create(day=day, food=private, meal="lunch")
    Intake.objects.create(day=day, food=serving, meal="dinner")
    obj = day if parent == "day" else day.plan
    response = logged_in_admin_client.get(
        reverse(f"admin:plans_{parent}_delete", args=[obj.pk])
    )
    assert response.status_code == 200
    assert serving.food.name.encode() in response.content
    assert b"Private label" not in response.content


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
