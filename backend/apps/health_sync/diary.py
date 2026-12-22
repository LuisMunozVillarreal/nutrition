"""Account-bound diary operations for the Android companion."""

from datetime import date, timedelta
from typing import Any

from django.core.exceptions import ObjectDoesNotExist, ValidationError
from django.db import DataError
from django.db.models import Q, Sum
from django.http import HttpRequest, JsonResponse
from django.utils import timezone
from django.views.decorators.csrf import csrf_exempt
from django.views.decorators.http import require_POST

from apps.foods.models import Serving
from apps.foods.off_reconciliation import reconcile_off_product
from apps.foods.open_food_facts import (
    equivalent_gtins,
    fetch_open_food_facts_product,
    normalize_gtin,
)
from apps.foods.signals.handlers.cupboard import (
    CupboardItemConsumptionTooBigError,
)
from apps.health_sync.auth import _response
from apps.health_sync.diary_writes import (
    MACROS,
    DiaryConflict,
    diary_date,
    mutate,
)
from apps.health_sync.models import HealthSyncDevice, HealthSyncGrant
from apps.health_sync.views import (
    UPLOAD_WINDOW_SECONDS,
    _device_from_request,
    _device_upload_rate_limited,
    _upload_ip_rate_limited,
)
from apps.measurements.models import Measurement
from apps.plans.models import Day, Intake
from apps.users.models import User


def _food(serving: Serving) -> dict[str, Any]:
    """Use serving IDs and stored nutrients for both products and recipes."""
    food = serving.food
    personal = getattr(food, "personalfood", None)
    product = personal or getattr(food, "foodproduct", None)
    return {
        "id": str(serving.pk),
        "name": str(food),
        "serving": (
            personal.serving_label
            if personal
            else f"{float(serving.serving_size):.12g} {serving.serving_unit}"
        ),
        "barcode": getattr(product, "barcode", "") or "",
        "recipe": hasattr(food, "recipe"),
        **{
            key: float(getattr(serving, field))
            for key, field in MACROS.items()
        },
    }


def _entry(
    item: Intake, day: str, food: dict[str, Any] | None, label: str
) -> dict[str, Any]:
    """Report the logged snapshot, even after the catalogue changes."""
    quantity = item.num_servings or 1
    if food is None:
        food = {
            "id": "",
            "name": "Custom entry",
            "barcode": "",
            "recipe": False,
        }
    return {
        "id": str(item.pk),
        "revision": item.updated_at.isoformat(),
        "date": day,
        "meal": item.meal,
        "food": {
            **food,
            "serving": label,
            **{
                key: float(getattr(item, field) / quantity)
                for key, field in MACROS.items()
            },
        },
        "quantity": float(quantity),
    }


def _snapshot(user: User, target: date) -> dict[str, Any]:
    """Read a two-week window without bootstrapping missing calendar rows."""
    dates = {target + timedelta(days=i) for i in range(-7, 8)}
    today = timezone.localdate()
    dates.update((today, today - timedelta(days=1)))
    foods = {}
    personal_labels = {}
    for serving in (
        Serving.visible_to(user.pk)
        .select_related(
            "food__foodproduct", "food__recipe", "food__personalfood"
        )
        .order_by("food__name", "pk")
    ):
        foods[serving.pk] = _food(serving)
        # Intakes store nutrient totals but not the original catalogue size.
        if hasattr(serving.food, "personalfood"):
            personal_labels[serving.pk] = foods[serving.pk]["serving"]
    days: dict[str, dict[str, Any]] = {
        value.isoformat(): {
            "date": value.isoformat(),
            "goal": None,
            "proteinGoal": None,
            "carbsGoal": None,
            "fatGoal": None,
            "steps": None,
            "exercise": None,
            "entries": [],
        }
        for value in sorted(dates)
    }
    calendar = (
        Day.objects.filter(plan__user=user, day__in=dates)
        .select_related("steps")
        .annotate(active_kcal=Sum("exercises__kcals"))
    )
    for day in calendar:
        record = days[day.day.isoformat()]
        if record["goal"] is not None:
            raise ValueError("Overlapping plans")
        record.update(
            goal=float(day.energy_kcal_goal),
            proteinGoal=float(day.protein_g_goal),
            carbsGoal=float(day.carbs_g_goal),
            fatGoal=float(day.fat_g_goal),
            steps=getattr(getattr(day, "steps", None), "steps", None),
            exercise=day.active_kcal,
        )
    items = (
        Intake.objects.filter(day__plan__user=user, day__day__in=dates)
        .select_related("day")
        .order_by("created_at", "pk")
    )
    for item in items:
        key = item.day.day.isoformat()
        label = personal_labels.get(item.food_id, "1 logged portion")
        days[key]["entries"].append(
            _entry(item, key, foods.get(item.food_id), label)
        )
    measurements = Measurement.objects.filter(user=user).order_by(
        "-created_at", "-pk"
    )[:90]
    return {
        "account": str(user.pk),
        "foods": list(foods.values()),
        "days": list(days.values()),
        "measurements": [
            {
                "date": timezone.localdate(row.created_at).isoformat(),
                "observedAt": row.created_at.isoformat(),
                "weight": float(row.weight),
                "bodyFat": (
                    float(row.body_fat_perc)
                    if row.body_fat_perc is not None
                    else None
                ),
            }
            for row in measurements
        ],
    }


def _lookup(user: User, raw: Any) -> JsonResponse:
    """Prefer a known serving, then offer a complete OFF draft for review."""
    barcode = normalize_gtin(raw) if isinstance(raw, str) else None
    if barcode is None:
        raise ValueError
    codes = equivalent_gtins(barcode)
    visible = Serving.visible_to(user.pk).select_related(
        "food__foodproduct", "food__recipe", "food__personalfood"
    )
    candidates = visible.filter(
        Q(food__foodproduct__barcode__in=codes)
        | Q(food__personalfood__barcode__in=codes)
    ).order_by("pk")
    local = candidates.first()
    if local:
        return _response({"food": _food(local)})
    try:
        product = fetch_open_food_facts_product(barcode, read_only=True)
    except ValueError:
        return _response({"error": "Food lookup temporarily unavailable"}, 503)
    if product is None or any(
        getattr(product, field) is None for field in MACROS.values()
    ):
        return _response({"food": None})
    # Diary consent never grants catalog writes, even for staff accounts.
    match = reconcile_off_product(product, may_update=False)
    if match is not None:
        local = visible.filter(food_id=match.pk).order_by("pk").first()
        if local:
            return _response({"food": _food(local)})
    return _response(
        {
            "food": {
                "id": "",
                "name": product.name,
                "serving": (
                    f"{product.nutritional_info_size:g} "
                    f"{product.nutritional_info_unit}"
                ),
                "barcode": barcode,
                "recipe": False,
                **{
                    key: float(getattr(product, field))
                    for key, field in MACROS.items()
                },
            }
        }
    )


def _limited() -> JsonResponse:
    """Advise the client when to retry a throttled request."""
    response = _response({"error": "Too many requests"}, 429)
    response["Retry-After"] = str(UPLOAD_WINDOW_SECONDS)
    return response


@csrf_exempt
@require_POST
def diary(request: HttpRequest) -> JsonResponse:
    """Require a browser-approved diary grant, never cookies or pairing alone.

    Args:
        request: A bounded JSON request with the current device bearer.

    Returns:
        A non-cacheable diary result or a redacted error.
    """
    if _upload_ip_rate_limited(request):
        return _limited()
    device = _device_from_request(request, touch=False)
    if device is None:
        return _response({"error": "Authentication required"}, 401)
    if _device_upload_rate_limited(device):
        return _limited()
    if not HealthSyncGrant.objects.filter(
        device=device, diary_consent=True
    ).exists():
        return _response({"error": "Sign in again to allow diary access"}, 403)
    return _dispatch(request, device)


def _dispatch(request: HttpRequest, device: HealthSyncDevice) -> JsonResponse:
    """Route an authorized request and redact database and validation errors."""
    # Lazy URL loading must not pin a temporarily replaced upload parser.
    from apps.health_sync.views import _json_body

    try:
        payload = _json_body(request)
        if not isinstance(payload, dict):
            raise ValueError
        if payload.get("action") == "lookup":
            return _lookup(device.user, payload.get("barcode"))
        if payload.get("action") == "snapshot":
            return _response(
                _snapshot(device.user, diary_date(payload.get("date")))
            )
        if payload.get("action") in ("measure", "save", "delete"):
            return _response(mutate(device, payload))
        raise ValueError
    except (
        User.DoesNotExist,
        HealthSyncDevice.DoesNotExist,
        HealthSyncGrant.DoesNotExist,
        PermissionError,
    ):
        return _response({"error": "Authentication required"}, 401)
    except (DiaryConflict, ObjectDoesNotExist):
        return _response(
            {"error": "Diary changed. Refresh and review this change."}, 409
        )
    except (
        ValueError,
        TypeError,
        KeyError,
        ArithmeticError,
        RecursionError,
        Day.MultipleObjectsReturned,
        DataError,
        ValidationError,
        CupboardItemConsumptionTooBigError,
    ):
        return _response({"error": "Invalid diary request"}, 400)
