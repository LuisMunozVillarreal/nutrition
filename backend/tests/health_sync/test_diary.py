"""Android diary contract against the browser grant and web database."""

# Integration tests compare effects across multiple related database rows.
# pylint: disable=too-many-locals

from concurrent.futures import ThreadPoolExecutor
from datetime import date
from decimal import Decimal
from threading import Barrier
from types import SimpleNamespace
from unittest.mock import patch
from uuid import uuid4

import pytest
from django.core.cache import cache
from django.db import connection, connections
from django.db.models.query import ModelIterable
from django.test import Client
from django.test.utils import CaptureQueriesContext
from django.utils import timezone

from apps.exercises.models import DaySteps, Exercise
from apps.foods import open_food_facts
from apps.foods.models import PersonalFood
from apps.foods.models.nutrients import NUTRIENT_LIST
from apps.foods.schema import CupboardMutation, RecipeMutation
from apps.health_sync.models import (
    DiaryMutation,
    HealthSyncAuthorization,
    HealthSyncDevice,
    HealthSyncGrant,
)
from apps.measurements.models import Measurement
from apps.plans.locks import lock_plan_owner
from apps.plans.models import Day, Intake, WeekPlan
from apps.plans.schema import PlanMutation, PlanQuery
from tests.foods.test_open_food_facts import BARCODE, _off_url, _payload
from tests.health_sync.test_browser_auth import (
    ISSUER,
    REDIRECT,
    VERIFIER,
    authorize,
    post,
)

pytestmark = pytest.mark.django_db
DATE = "2023-01-09"
SNAPSHOT = {"action": "snapshot", "date": DATE}


@pytest.fixture(autouse=True)
def limits():
    """Keep cache counters local to each scenario."""
    cache.clear()
    yield
    cache.clear()


def _tokens(client, user, legacy=False):
    fields = {} if legacy else {"diary_consent": True}
    consent = authorize(client, user, **fields).json()
    assert (
        HealthSyncAuthorization.objects.get(user=user).diary_consent
        is not legacy
    )
    return post(
        client,
        "token",
        {
            "grant_type": "authorization_code",
            "code": consent["code"],
            "diary_consent": True,  # Exchange cannot upgrade consent.
            "code_verifier": VERIFIER,
            "redirect_uri": REDIRECT,
            "issuer": ISSUER,
        },
    ).json()


def _send(client, token, data=...):
    if data is ...:
        data = SNAPSHOT
    return post(client, "diary", data, HTTP_AUTHORIZATION=f"Bearer {token}")


def test_diary_requires_renewable_consent(client, user_factory):
    """Reject unpaired, static, pre-upgrade and silently renewed credentials."""
    user = user_factory()
    assert authorize(client, user, diary_consent=1).status_code == 400
    assert _send(client, "invalid").status_code == 401
    static, _device = HealthSyncDevice.issue(user, "legacy")
    assert _send(client, static).status_code == 403
    old = _tokens(client, user, legacy=True)
    assert _send(client, old["access_token"]).status_code == 403
    renewed = post(
        client,
        "token",
        {
            "grant_type": "refresh_token",
            "issuer": ISSUER,
            "refresh_token": old["refresh_token"],
            "next_refresh_token": "n" * 43,
        },
    ).json()
    assert _send(client, renewed["access_token"]).status_code == 403
    token = _tokens(client, user)["access_token"]
    response = _send(client, token)
    assert response.status_code == 200
    assert response["Cache-Control"] == "no-store"
    assert response.json()["account"] == str(user.pk)
    assert _send(client, renewed["access_token"]).status_code == 403


@pytest.fixture
def account(client, user_factory):
    """Issue a renewable diary credential."""
    user = user_factory()
    return user, _tokens(client, user)["access_token"]


def _day(snapshot, value=DATE):
    return next(item for item in snapshot["days"] if item["date"] == value)


def test_snapshot_only_reads_owned_calendar_and_shared_servings(
    client, account, day_factory, food_product_factory, recipe_factory
):
    """Map serving macros, manual totals, activity and gaps without creating days."""
    user, token = account
    day = day_factory(plan__user=user, plan__measurement__user=user)
    other = day_factory()
    DaySteps.objects.create(day=day, steps=8000)
    Exercise.objects.create(day=day, type="run", kcals=175)
    Exercise.objects.create(day=day, type="gym", kcals=90)
    product = food_product_factory()
    serving = product.servings.order_by("pk").first()
    recipe = recipe_factory().servings.get()
    Intake.objects.create(day=other, food=recipe, meal="breakfast")
    item = Intake.objects.create(
        day=day, food=serving, meal="lunch", num_servings=2
    )
    manual = Intake.objects.create(
        day=day, meal="snack", energy_kcal=60, num_servings=2
    )
    day.refresh_from_db()
    count = Day.objects.count()
    result = _send(client, token).json()
    assert Day.objects.count() == count
    assert len(result["measurements"]) == 1
    assert result["account"] == str(user.pk)
    foods = {food["id"]: food for food in result["foods"]}
    assert len(foods) == product.servings.count() + 1
    assert foods[str(recipe.pk)]["recipe"] is True
    assert foods[str(recipe.pk)]["kcal"] == float(recipe.energy_kcal)
    assert foods[str(serving.pk)] == {
        "id": str(serving.pk),
        "name": "Ocado Chicken Breast",
        "recipe": False,
        "serving": "100 g",
        "kcal": 106,
        "protein": 25,
        "carbs": 0.3,
        "fat": 0.5,
        "barcode": product.barcode,
    }
    today = _day(result)
    assert today["goal"] == float(day.energy_kcal_goal)
    assert today["proteinGoal"] == float(day.protein_g_goal)
    assert today["carbsGoal"] == float(day.carbs_g_goal)
    assert today["fatGoal"] == float(day.fat_g_goal)
    assert today["steps"] == 8000
    assert today["exercise"] == 265
    lunch, snack = today["entries"]
    assert lunch["id"] == str(item.pk)
    assert lunch["revision"] and lunch["date"] == DATE
    assert lunch["meal"] == "lunch" and lunch["quantity"] == 2
    assert lunch["food"] == dict(
        foods[str(serving.pk)], serving="1 logged portion"
    )
    assert snack["id"] == str(manual.pk)
    assert snack["quantity"] == 2
    assert snack["food"]["serving"] == "1 logged portion"
    assert snack["food"]["kcal"] == 30
    assert snack["food"]["kcal"] * snack["quantity"] == 60
    yesterday = _day(result, "2023-01-08")
    assert yesterday["goal"] is None and yesterday["entries"] == []


@pytest.mark.parametrize(
    "data",
    [
        None,
        [],
        {},
        {"action": "unsupported"},
        {"action": "snapshot", "date": "20230109"},
        {"action": "snapshot", "date": 1},
        {"action": "snapshot", "date": "9999-12-31"},
    ],
)
def test_invalid_request(client, account, data):
    """Do not expose raw parsing or calendar exceptions."""
    assert _send(client, account[1], data).status_code == 400


def test_diary_parser_failure_is_scoped_and_redacted(client, account):
    """Redact shared parser failures without affecting subsequent requests."""

    def fail(_request):
        raise ValueError("private parser detail")

    token = account[1]
    with pytest.MonkeyPatch.context() as patch:
        patch.setattr("apps.health_sync.views._json_body", fail)
        response = _send(client, token)
        assert response.status_code == 400
        assert response.json() == {"error": "Invalid diary request"}
    assert _send(client, token).status_code == 200


def _change(user, action="save", **kwargs):
    return {
        "requestId": str(uuid4()),
        "account": str(user.pk),
        "action": action,
        **kwargs,
    }


def test_measure_replay_backdate_and_isolation(client, account, user_factory):
    """Preserve the local date and do not inherit future body fat or repeat saves."""
    user, token = account
    other = user_factory()
    value = {"date": DATE, "weight": 72.4, "bodyFat": 21.2}
    request = _change(user, "measure", measurement=value)
    first = _send(client, token, request)
    assert first.status_code == 200
    assert _send(client, token, request).json() == first.json()
    assert Measurement.objects.filter(user=user).count() == 1
    assert first.json()["id"] == str(Measurement.objects.get(user=user).pk)
    assert first.json()["revision"]
    value["weight"] = 74
    assert _send(client, token, request).status_code == 409
    assert (
        _send(client, token, dict(request, account=str(other.pk))).status_code
        == 409
    )
    assert (
        _send(
            client,
            _tokens(client, other)["access_token"],
            dict(request, account=str(other.pk)),
        ).status_code
        == 200
    )
    for when in ["2023-01-08", "2023-01-10"]:
        weight = {"date": when, "weight": 70}
        assert (
            _send(
                client, token, _change(user, "measure", measurement=weight)
            ).status_code
            == 200
        )
    history = Measurement.objects.filter(user=user).order_by("created_at")
    assert history[0].calculation_body_fat_perc is None
    assert history[2].calculation_body_fat_perc == Decimal("21.2")
    assert _send(client, token).json()["measurements"] == [
        {
            "date": "2023-01-10",
            "observedAt": history[2].created_at.isoformat(),
            "weight": 70,
            "bodyFat": None,
        },
        {
            "date": DATE,
            "observedAt": history[1].created_at.isoformat(),
            "weight": 72.4,
            "bodyFat": 21.2,
        },
        {
            "date": "2023-01-08",
            "observedAt": history[0].created_at.isoformat(),
            "weight": 70,
            "bodyFat": None,
        },
    ]


def test_snapshot_preserves_measurement_instant_across_midnight(
    client, account
):
    """Return the instant even when the server sees the previous day."""
    user, token = account
    reading = {
        "date": DATE,
        "observedAt": f"{DATE}T00:15:00.123456+02:00",
        "weight": 72,
    }
    request = _change(user, "measure", measurement=reading)
    assert _send(client, token, request).status_code == 200
    with timezone.override("UTC"):
        row = _send(client, token).json()["measurements"][0]
    assert row["date"] == "2023-01-08"
    assert row["observedAt"] == "2023-01-08T22:15:00.123456+00:00"


def test_measure_uses_observation_not_upload_time(client, account):
    """Late offline uploads must not inherit later body fat on the same day."""
    user, token = account
    for reading in [
        {"observedAt": f"{DATE}T12:30:00Z", "weight": 72, "bodyFat": 21},
        {"observedAt": f"{DATE}T13:00:00.123456+01:00", "weight": 71},
        {"observedAt": f"{DATE}T12:31Z", "weight": 73},
    ]:
        request = _change(
            user, "measure", measurement={"date": DATE, **reading}
        )
        assert _send(client, token, request).status_code == 200
    history = Measurement.objects.order_by("created_at")
    assert history[0].created_at.isoformat() == f"{DATE}T12:00:00.123456+00:00"
    assert history[0].calculation_body_fat_perc is None
    assert history[2].calculation_body_fat_perc == 21
    rows = _send(client, token).json()["measurements"]
    assert [row["weight"] for row in rows] == [73, 72, 71]


@pytest.mark.parametrize(
    "invalid",
    [
        None,
        1,
        "bad",
        f"{DATE}T12:00",
        f"{DATE}T12:00+00:60",
        "2023-01-08T12:00Z",
    ],
)
def test_measure_invalid_observation(client, account, invalid):
    """Require a valid offset timestamp on the submitted calendar date."""
    user, token = account
    reading = {"date": DATE, "weight": 72, "observedAt": invalid}
    request = _change(user, "measure", measurement=reading)
    assert _send(client, token, request).status_code == 400
    assert (
        not Measurement.objects.exists() and not DiaryMutation.objects.exists()
    )


def test_measure_validation_and_throttling(client, account, settings):
    """Validate types and field precision before committing a measurement."""
    user, token = account
    for invalid in [
        {"weight": True},
        {"weight": "80"},
        {"weight": 0},
        {"weight": 75.34},
        {"bodyFat": 0},
        {"bodyFat": 100},
        {"bodyFat": 10.01},
        {"weight": 1e300},
    ]:
        request = _change(
            user,
            "measure",
            measurement={"date": DATE, "weight": 75, **invalid},
        )
        assert _send(client, token, request).status_code == 400
    assert not Measurement.objects.exists()
    settings.HEALTH_SYNC_UPLOADS_PER_DEVICE = 1
    assert _send(client, token).status_code == 429
    with pytest.MonkeyPatch.context() as patch:
        patch.setattr("apps.health_sync.views.UPLOAD_ATTEMPTS_PER_IP", 1)
        assert _send(client, token)["Retry-After"] == "60"


DRAFT = {
    "id": "",
    "name": "My soup",
    "serving": "1 bowl",
    "kcal": 120.5,
    "carbs": 12,
    "fat": 4,
    "protein": 8,
    "barcode": "4006381333931",
}


def _save(user, food=..., **kwargs):
    if food is ...:
        food = DRAFT
    entry = {
        "id": "",
        "revision": "",
        "meal": "lunch",
        "date": DATE,
        "food": food,
        "quantity": 2,
        **kwargs,
    }
    return _change(user, entry=entry)


def test_entries_follow_creation_not_meal_order(client, account, day_factory):
    """A later breakfast sets the last quantity even after dinner was logged."""
    user, token = account
    day_factory(plan__user=user)
    for meal, quantity in [("dinner", 2), ("breakfast", 1.5)]:
        request = _save(user, meal=meal, quantity=quantity)
        assert _send(client, token, request).status_code == 200
    entries = _day(_send(client, token).json())["entries"]
    assert [item["quantity"] for item in entries] == [2, 1.5]


def test_snapshot_separates_logged_portion_from_changed_serving(
    client, account, day_factory, food_product_factory
):
    """Keep historical nutrients separate from the current catalogue amount."""
    user, token = account
    day = day_factory(plan__user=user)
    product = food_product_factory()
    serving = product.servings.get(serving_size=100, serving_unit="g")
    Intake.objects.create(day=day, food=serving, meal="lunch", num_servings=2)
    product.servings.filter(pk=serving.pk).update(
        serving_size=50, energy_kcal=53
    )

    snapshot = _send(client, token).json()
    entry = _day(snapshot)["entries"][0]
    foods = {food["id"]: food for food in snapshot["foods"]}
    current = foods[str(serving.pk)]
    assert current["serving"] == "50 g" and current["kcal"] == 53
    assert entry["food"]["serving"] == "1 logged portion"
    assert entry["food"]["kcal"] * entry["quantity"] == 212
    assert _send(client, token, _save(user, current)).status_code == 200
    assert Intake.objects.latest("pk").energy_kcal == 106


@pytest.fixture(params=["manual", "catalogue"])
def logged_intake(
    request, account, day_factory, food_product_factory, cupboard_item_factory
):
    """Log a manual intake or change a serving after it has been logged."""
    user, _ = account
    day = day_factory(plan__user=user, plan__measurement__user=user)
    stock = None
    if request.param == "manual":
        item = Intake.objects.create(
            day=day,
            meal="lunch",
            num_servings=2,
            notes="web",
            energy_kcal=62,
            protein_g=7,
            fibre_carbs_g=Decimal("2.8"),
            sodium_mg=Decimal("123.46"),
        )
    else:
        product = food_product_factory(potassium_mg=12, fibre_carbs_g=3)
        stock = cupboard_item_factory(food=product, owner=user)
        serving = product.servings.get(serving_size=100, serving_unit="g")
        item = Intake.objects.create(
            day=day, food=serving, meal="lunch", num_servings=2
        )
        product.servings.filter(pk=serving.pk).update(
            serving_size=50, energy_kcal=10, potassium_mg=0, fibre_carbs_g=0
        )
    item.refresh_from_db()
    return item, stock


def test_edit_preserves_logged_nutrients(client, account, logged_intake):
    """Moving and scaling an intake must use its original server-side totals."""
    user, token = account
    item, stock = logged_intake
    day = item.day
    original = {key: getattr(item, key) for key in NUTRIENT_LIST}
    entry = _day(_send(client, token).json())["entries"][0]
    entry["food"]["kcal"] = 999
    entry.update(meal="snack", date="2023-01-10")
    result = _send(client, token, _change(user, entry=entry))
    assert result.status_code == 200
    moved = Intake.objects.get()
    assert moved.food == item.food and moved.notes == item.notes
    assert moved.meal == "snack" and moved.num_servings == 2
    if stock is not None:
        stock.refresh_from_db()
        assert stock.consumed_perc == Decimal("62.50")
        link = stock.consumptions.get()
        assert link.resolved_consumed_snapshot == (200, "g")
    assert {key: getattr(moved, key) for key in NUTRIENT_LIST} == original
    day.refresh_from_db()
    assert day.energy_kcal == 0 and moved.day.energy_kcal == item.energy_kcal
    entry.update(result.json(), quantity=1)
    assert _send(client, token, _change(user, entry=entry)).status_code == 200
    moved.refresh_from_db()
    assert moved.num_servings == 1 and moved.food == item.food
    assert moved.day.energy_kcal == moved.energy_kcal == item.energy_kcal / 2
    assert not PersonalFood.objects.exists()
    if stock is None:
        assert moved.sodium_mg == Decimal("61.73") and moved.iron_perc is None
    else:
        assert moved.potassium_mg == 12
        stock.refresh_from_db()
        assert stock.consumed_perc == Decimal("31.25")
        assert stock.consumptions.get().intake == moved


def test_edit_does_not_consume_new_stock_but_copy_does(
    client, account, day_factory, food_product_factory, cupboard_item_factory
):
    """A purchase after the original log only applies to new portions."""
    user, token = account
    day = day_factory(plan__user=user)
    product = food_product_factory()
    serving = product.servings.get(serving_size=100, serving_unit="g")
    item = Intake.objects.create(day=day, food=serving, meal="lunch")
    stock = cupboard_item_factory(food=product, owner=user)
    entry = _day(_send(client, token).json())["entries"][0]
    entry.update(quantity=2)
    response = _send(client, token, _change(user, entry=entry))
    assert response.status_code == 200
    assert not stock.consumptions.exists()
    copy = _save(
        user,
        sourceId=str(item.pk),
        sourceRevision=response.json()["revision"],
        quantity=1,
    )
    assert _send(client, token, copy).status_code == 200
    assert stock.consumptions.get().consumed_amount == 100


def test_edit_scales_legacy_stock_once(
    client, account, day_factory, food_product_factory, cupboard_item_factory
):
    """Legacy links without a snapshot must not apply a quantity change twice."""
    user, token = account
    day = day_factory(plan__user=user)
    product = food_product_factory()
    stock = cupboard_item_factory(food=product, owner=user)
    serving = product.servings.get(serving_size=100, serving_unit="g")
    Intake.objects.create(day=day, food=serving, meal="lunch", num_servings=2)
    stock.consumptions.update(
        num_servings=None, consumed_amount=None, consumed_unit=None
    )
    entry = _day(_send(client, token).json())["entries"][0]
    entry.update(quantity=1)
    assert _send(client, token, _change(user, entry=entry)).status_code == 200
    assert stock.consumptions.get().consumed_amount == 100


def test_copy_uses_locked_source(client, account, logged_intake):
    """Only the original intake defines copied food, quantity basis and totals."""
    user, token = account
    item, stock = logged_intake
    entry = _day(_send(client, token).json())["entries"][0]
    request = _save(
        user,
        dict(entry["food"], kcal=999),
        sourceId=entry["id"],
        sourceRevision=entry["revision"],
        quantity=1,
        meal="dinner",
        date="2023-01-10",
    )
    result = _send(client, token, request)
    assert result.status_code == 200
    copied = Intake.objects.get(pk=result.json()["id"])
    assert copied.pk != item.pk and copied.food == item.food
    assert copied.num_servings == 1 and copied.meal == "dinner"
    assert copied.energy_kcal == copied.day.energy_kcal == item.energy_kcal / 2
    assert copied.fibre_carbs_g == item.fibre_carbs_g / 2
    assert not PersonalFood.objects.exists()
    if stock is not None:
        stock.refresh_from_db()
        assert stock.consumed_perc == Decimal("93.75")
        assert stock.consumptions.count() == 2
    item.meal = "breakfast"
    item.save()
    assert _send(client, token, request).json() == result.json()
    assert (
        _send(client, token, _change(user, entry=request["entry"])).status_code
        == 409
    )
    assert Intake.objects.count() == 2


@pytest.mark.parametrize("copy", [False, True])
@pytest.mark.parametrize("template_first", [False, True])
def test_missing_week_locks_source_and_template_in_pk_order(
    client, account, week_plan_factory, copy, template_first
):
    """A diary write must take the same plan order as an admin intake move."""
    user, token = account
    starts = [date(2023, 1, 9), date(2023, 1, 16)]
    if template_first:
        starts.reverse()
    first = week_plan_factory(
        user=user, measurement__user=user, start_date=starts[0]
    )
    Measurement.objects.filter(pk=first.measurement_id).update(
        created_at=timezone.now().replace(year=2022, month=12, day=1)
    )
    second = week_plan_factory(
        user=user, measurement=first.measurement, start_date=starts[1]
    )
    source = second if template_first else first
    item = Intake.objects.create(
        day=source.days.get(day_num=1), meal="lunch", energy_kcal=100
    )
    revision = item.updated_at.isoformat()
    reference = (
        {"sourceId": str(item.pk), "sourceRevision": revision}
        if copy
        else {"id": str(item.pk), "revision": revision}
    )
    locks = []
    rows = ModelIterable.__iter__

    def record_locks(iterable):
        for row in rows(iterable):
            if iterable.queryset.query.select_for_update and isinstance(
                row, (Measurement, WeekPlan, Day, Intake)
            ):
                locks.append((type(row), row.pk))
            yield row

    request = _save(user, date="2023-01-23", **reference)
    with patch.object(ModelIterable, "__iter__", record_locks):
        result = _send(client, token, request)
    assert result.status_code == 200
    saved = Intake.objects.get(pk=result.json()["id"])
    assert saved.day.day == date(2023, 1, 23)
    assert (saved.pk != item.pk) == copy
    # Nested model saves can request locks already held by the transaction.
    assert list(dict.fromkeys(locks)) == [
        (Measurement, first.measurement_id),
        (WeekPlan, first.pk),
        (WeekPlan, second.pk),
        (WeekPlan, saved.day.plan_id),
        (Day, item.day_id),
        (Day, saved.day_id),
        (Intake, item.pk),
    ]


def test_copy_checks_owner_and_revision(client, account, day_factory):
    """Reject another account's version, partial sources or simultaneous edits."""
    user, token = account
    own = Intake.objects.create(day=day_factory(plan__user=user), meal="lunch")
    other = Intake.objects.create(day=day_factory(), meal="lunch")
    for source, code in [
        (
            {
                "sourceId": str(other.pk),
                "sourceRevision": other.updated_at.isoformat(),
            },
            409,
        ),
        ({"sourceId": str(own.pk), "sourceRevision": "stale"}, 409),
        ({"sourceRevision": "stale"}, 400),
        ({"sourceId": str(own.pk)}, 400),
        ({"sourceId": "bad", "sourceRevision": "revision"}, 400),
        (
            {
                "sourceId": str(own.pk),
                "sourceRevision": own.updated_at.isoformat(),
                "id": str(own.pk),
                "revision": own.updated_at.isoformat(),
            },
            400,
        ),
    ]:
        assert _send(client, token, _save(user, **source)).status_code == code
    assert (
        not DiaryMutation.objects.exists()
        and not PersonalFood.objects.exists()
    )
    assert Intake.objects.count() == 2


def test_save_edit_move_delete_and_replay(
    client, account, day_factory, recipe_factory
):
    """Only the first write may use a revision, including after a web edit."""
    user, token = account
    day = day_factory(plan__user=user, plan__measurement__user=user)
    recipe = recipe_factory().servings.get()
    create = _save(user, {"id": str(recipe.pk), "kcal": 1})
    saved = _send(client, token, create)
    assert saved.status_code == 200
    assert _send(client, token, create).json() == saved.json()
    item = Intake.objects.get()
    assert item.food == recipe
    assert item.energy_kcal == 2 * recipe.energy_kcal
    entry = _day(_send(client, token).json())["entries"][0]
    assert entry["food"]["serving"] == "1 logged portion"
    assert saved.json() == {"id": entry["id"], "revision": entry["revision"]}
    change = _change(
        user, entry=dict(entry, meal="snack", date="2023-01-10", quantity=1.5)
    )
    moved = _send(client, token, change)
    assert moved.status_code == 200
    assert moved.json()["revision"] != entry["revision"]
    day.refresh_from_db()
    item.refresh_from_db()
    assert (
        day.energy_kcal == 0
        and item.day.energy_kcal == recipe.energy_kcal * Decimal("1.5")
    )
    assert item.day.day == date(2023, 1, 10) and item.meal == "snack"
    assert _send(client, token, _change(user, entry=entry)).status_code == 409
    item.meal = "breakfast"
    item.save()
    stale = _change(user, "delete", entry=moved.json())
    assert _send(client, token, stale).status_code == 409
    latest = _day(_send(client, token).json(), "2023-01-10")["entries"][0]
    delete = _change(user, "delete", entry=latest)
    response = _send(client, token, delete)
    assert response.status_code == 200
    assert response.json()["id"] == str(item.pk)
    assert _send(client, token, delete).json() == response.json()
    assert _send(client, token, _change(user, entry=latest)).status_code == 409
    assert not Intake.objects.exists()


def test_draft_is_private_and_web_backed(client, account, day_factory):
    """Use a real serving without allowing mobile writes to the shared catalog."""
    user, token = account
    day = day_factory(plan__user=user, plan__measurement__user=user)
    other = day_factory().plan.user
    create = _save(user)
    result = _send(client, token, create)
    assert result.status_code == 200
    assert result.json() == _send(client, token, create).json()
    item = Intake.objects.get()
    assert item.food.food.name == DRAFT["name"]
    day.refresh_from_db()
    assert day.energy_kcal == 241
    snapshot = _send(client, token).json()
    food = dict(DRAFT, id=str(item.food_id), recipe=False)
    assert snapshot["foods"] == [food]
    assert _day(snapshot)["entries"][0]["food"] == food
    other_token = _tokens(client, other)["access_token"]
    foreign = _send(client, other_token).json()
    assert not foreign["foods"] and not _day(foreign)["entries"]
    assert _send(client, other_token, _save(other, food)).status_code == 400
    for action in ("save", "delete"):
        request = _change(other, action, entry=_day(snapshot)["entries"][0])
        assert _send(client, other_token, request).status_code == 409
    assert Intake.objects.get() == item


def test_invalid_or_conflicting_mutations(client, account, day_factory):
    """Reject invalid fields, unsupported precision and stale credentials."""
    user, token = account
    assert _send(client, token, _save(user)).status_code == 400
    day_factory(plan__user=user, plan__measurement__user=user)
    for field, value in [
        ("meal", "no"),
        ("quantity", 0),
        ("quantity", 0.05),
        ("quantity", True),
        ("quantity", 99999999),
        ("revision", "old"),
        ("id", 1),
    ]:
        assert (
            _send(client, token, _save(user, **{field: value})).status_code
            == 400
        )
    for field, value in [
        ("name", ""),
        ("name", "x" * 256),
        ("name", "a\x00b"),
        ("serving", ""),
        ("barcode", "invalid"),
        ("carbs", -1),
        ("protein", 0.001),
        ("recipe", True),
        ("id", "-1"),
    ]:
        assert (
            _send(
                client, token, _save(user, dict(DRAFT, **{field: value}))
            ).status_code
            == 400
        )
    for field, value in [
        ("requestId", 1),
        ("account", 1),
        ("requestId", uuid4().hex),
        ("requestId", "bad"),
    ]:
        assert (
            _send(
                client, token, dict(_save(user), **{field: value})
            ).status_code
            == 400
        )
    assert (
        _send(client, token, _change(user, "delete", entry={})).status_code
        == 400
    )
    assert not Intake.objects.exists()
    assert not _send(client, token).json()["foods"]


def test_barcode_local_then_provider_never_writes(
    client, account, food_product_factory, requests_mock, day_factory
):
    """A remote draft remains read-only until explicitly reviewed and logged."""
    user, token = account
    day_factory(plan__user=user, plan__measurement__user=user)
    product = food_product_factory(barcode="0036000291452")
    lookup = {"action": "lookup", "barcode": "036000291452"}
    with CaptureQueriesContext(connection) as queries:
        found = _send(client, token, lookup).json()
        assert found["food"]["id"] == str(
            product.servings.order_by("pk").first().pk
        )
        assert not requests_mock.called
        requests_mock.get(_off_url(), json=_payload(quantity="250 ml"))
        lookup["barcode"] = BARCODE
        draft = _send(client, token, lookup).json()["food"]
        assert draft["id"] == "" and draft["barcode"] == BARCODE
        assert draft["serving"] == "100 ml" and draft["kcal"] == 539
        assert draft["protein"] == 6.3
        assert _send(client, token, lookup).json()["food"] == draft
    assert all(row["sql"].split()[0] == "SELECT" for row in queries)
    assert _send(client, token, _save(user, draft)).status_code == 200
    assert _send(client, token, lookup).json()["food"]["id"] == str(
        Intake.objects.get().food_id
    )
    assert requests_mock.call_count == 1


def test_invalid_missing_or_failed_lookup(client, account, requests_mock):
    """Reject malformed scans, avoid inventing macros and redact provider errors."""
    token = account[1]
    for value in (None, 12, "12345678", ""):
        assert (
            _send(
                client, token, {"action": "lookup", "barcode": value}
            ).status_code
            == 400
        )
    assert not requests_mock.called
    for code, response in [
        (BARCODE, {"status": "failure"}),
        ("96385074", _payload(nutriments={})),
    ]:
        requests_mock.get(_off_url(code), json=response)
        assert _send(
            client, token, {"action": "lookup", "barcode": code}
        ).json() == {"food": None}
    requests_mock.get(_off_url("036000291452"), status_code=503)
    assert (
        _send(
            client, token, {"action": "lookup", "barcode": "036000291452"}
        ).status_code
        == 503
    )


def test_expired_while_waiting_for_owner(client, account, monkeypatch):
    """Recheck the authorization after the owner lock, even on retries."""
    user, token = account

    def expire(**kwargs):
        owner = lock_plan_owner(**kwargs)
        HealthSyncGrant.objects.update(access_expires_at=timezone.now())
        return owner

    monkeypatch.setattr(
        "apps.health_sync.diary_writes.lock_plan_owner", expire
    )
    change = _change(user, "measure", measurement={"weight": 71, "date": DATE})
    assert _send(client, token, change).status_code == 401
    assert not Measurement.objects.exists()
    assert not DiaryMutation.objects.exists()


def test_no_cross_account_access_via_web(
    client, account, day_factory, recipe_factory
):
    """Do not accept a guessed private ID through GraphQL or recipe writes."""
    user, token = account
    day_factory(plan__user=user)
    other = day_factory(plan__user__is_staff=True)
    assert _send(client, token, _save(user)).status_code == 200
    assert _send(client, token, _save(user)).status_code == 200
    food = PersonalFood.objects.get()
    pk = str(food.servings.get().pk)
    info = SimpleNamespace(context=SimpleNamespace(user=other.plan.user))
    assert PlanQuery().intake_food(info, pk) is None
    with pytest.raises(ValueError, match="Serving not found"):
        PlanMutation().create_intake(
            info, "lunch", 1, day_id=other.pk, food_id=pk
        )
    with pytest.raises(ValueError, match="Serving not found"):
        RecipeMutation().add_recipe_ingredient(
            info, str(recipe_factory().pk), pk
        )
    with pytest.raises(ValueError, match="Food not found"):
        CupboardMutation().create_cupboard_item(info, str(food.pk), DATE)
    assert not other.intakes.exists()


def test_overlapping_days_and_malformed_food(client, account, day_factory):
    """Fail closed on bad nested data and ambiguous calendar targets."""
    user, token = account
    day_factory(plan__user=user)
    assert _send(client, token, _save(user, None)).status_code == 400
    day_factory(plan__user=user, plan__start_date=date(2023, 1, 8), day_num=2)
    assert _send(client, token).status_code == 400
    assert _send(client, token, _save(user)).status_code == 400
    assert not Intake.objects.exists()


def test_atomic_failure_and_repair(client, account, day_factory, monkeypatch):
    """Roll back auto-created days, serving and intake if the receipt fails."""
    user, token = account
    day = day_factory(plan__user=user, plan__measurement__user=user)
    day.delete()
    request = _save(user, dict(DRAFT, barcode=""))

    def fail(**_kwargs):
        raise ValueError("private error")

    with monkeypatch.context() as scoped:
        scoped.setattr(DiaryMutation.objects, "create", fail)
        response = _send(client, token, request)
        assert (
            response.status_code == 400 and b"private" not in response.content
        )
    assert not Intake.objects.exists() and not PersonalFood.objects.exists()
    assert not Day.objects.filter(day=DATE).exists()
    assert _send(client, token, request).status_code == 200
    assert Intake.objects.get().day.day.isoformat() == DATE


def test_shared_provider_quota(client, account, requests_mock, monkeypatch):
    """Apply one rolling cache quota to web and mobile requests."""
    monkeypatch.setattr(open_food_facts, "OFF_RATE_LIMIT_MAX_REQUESTS", 1)
    requests_mock.get(_off_url(), json=_payload())
    open_food_facts.fetch_open_food_facts_product(BARCODE)
    assert (
        _send(
            client, account[1], {"action": "lookup", "barcode": "96385074"}
        ).status_code
        == 503
    )
    assert requests_mock.call_count == 1


@pytest.mark.django_db(transaction=True)
@pytest.mark.skipif(
    connection.vendor != "postgresql", reason="Row locks require PostgreSQL"
)
def test_simultaneous_replay_and_stale_edit(account, day_factory):
    """Serialize duplicate creates and reject a concurrent edit or delete."""
    user, token = account
    day_factory(plan__user=user)
    start = Barrier(2, timeout=15)

    def send(payload):
        try:
            start.wait()
            return _send(Client(), token, payload)
        finally:
            connections.close_all()

    with ThreadPoolExecutor(max_workers=2) as pool:
        request = _save(user)
        futures = [pool.submit(send, request) for _ in range(2)]
        first, second = [future.result(timeout=30) for future in futures]
        assert first.status_code == second.status_code == 200
        assert first.json() == second.json()
        assert Intake.objects.count() == 1
        change = _save(user, meal="snack", **first.json())
        delete = _change(user, "delete", entry=first.json())
        results = pool.map(send, [change, delete], timeout=30)
        assert sorted(response.status_code for response in results) == [
            200,
            409,
        ]
    assert DiaryMutation.objects.count() == 2
