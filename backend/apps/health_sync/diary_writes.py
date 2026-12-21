"""Transactional diary changes shared by all of an account's devices."""

import hashlib
import json
import re
from datetime import date, datetime
from decimal import Decimal
from typing import Any, cast
from uuid import UUID

from django.db import models, router, transaction
from django.utils import timezone

from apps.foods.models import PersonalFood, Serving
from apps.foods.models.nutrients import NUTRIENT_LIST
from apps.foods.models.units import UNIT_UNIT
from apps.foods.open_food_facts import normalize_gtin
from apps.health_sync.models import (
    DiaryMutation,
    HealthSyncDevice,
    HealthSyncGrant,
)
from apps.libs.graphql import (
    validated_non_negative_decimal,
    validated_percentage_decimal,
    validated_positive_decimal,
)
from apps.measurements.models import Measurement
from apps.plans.locks import lock_plan_aggregate_rows, lock_plan_owner
from apps.plans.models import Day, Intake
from apps.plans.services import ensure_day
from apps.users.models import User

MACROS = {
    "kcal": "energy_kcal",
    "protein": "protein_g",
    "carbs": "carbs_g",
    "fat": "fat_g",
}


class DiaryConflict(Exception):
    """Reject stale edits, reused request IDs and account switches."""


def diary_date(value: Any) -> date:
    """Accept only canonical dates with room for the surrounding week.

    Args:
        value: Local date in the Android diary.

    Returns:
        Parsed calendar date.

    Raises:
        ValueError: For a noncanonical or out-of-range date.
    """
    parsed = date.fromisoformat(value)
    if parsed.isoformat() != value or parsed.year in (1, 9999):
        raise ValueError
    return parsed


def _number(value: Any) -> float:
    """Exclude booleans and numeric strings before model precision checks."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError
    return value


def _measure(user: User, data: dict[str, Any]) -> tuple[int, str]:
    """Record a weight with optional explicitly measured body fat."""
    when = diary_date(data["date"])
    observed = data.get("observedAt", "")
    if observed != "" and not re.fullmatch(
        rf"{when.isoformat()}T\d\d:\d\d"
        r"(?::\d\d(?:\.\d{1,9})?)?(?:Z|[+-]\d\d:[0-5]\d)",
        observed,
    ):
        raise ValueError
    instant = datetime.fromisoformat(observed) if observed else None
    body = data.get("bodyFat")
    row = Measurement.objects.create(
        user=user,
        weight=validated_positive_decimal(
            _number(data["weight"]),
            "weight",
            Measurement._meta.get_field("weight"),
        ),
        body_fat_perc=(
            validated_percentage_decimal(
                _number(body),
                "bodyFat",
                Measurement._meta.get_field("body_fat_perc"),
            )
            if body is not None
            else None
        ),
    )
    # Web measurements use auto_now_add for the measurement date. Backdating
    # must also rebuild the fallback as of that date, not today's latest value.
    row.created_at = instant or timezone.localtime(row.created_at).replace(
        year=when.year, month=when.month, day=when.day
    )
    if body is None:
        row.body_fat_calculation_perc = row.body_fat_snapshot_candidate()
    row.save(update_fields=["created_at", "body_fat_calculation_perc"])
    return row.pk, row.updated_at.isoformat()


def _label(text: Any) -> str:
    """Accept a nonempty printable food name or serving description."""
    if (
        not isinstance(text, str)
        or not text.isprintable()
        or not 1 <= len(text.strip()) <= 255
    ):
        raise ValueError
    return text.strip()


def _pk(value: Any) -> int:
    """Keep model identifiers within the signed database key range."""
    if not re.fullmatch(r"[1-9][0-9]{0,18}", value) or int(value) >= 2**63:
        raise ValueError
    return int(value)


def _serving(user: User, food: dict[str, Any]) -> Serving:
    """Trust only accessible IDs or create an account-private reviewed label."""
    if not isinstance(food, dict):
        raise ValueError
    if food.get("id", "") != "":
        try:
            return Serving.visible_to(user.pk).get(pk=_pk(food["id"]))
        except Serving.DoesNotExist as exc:
            raise ValueError from exc
    raw = food.get("barcode", "")
    barcode = normalize_gtin(raw) if isinstance(raw, str) and raw else ""
    if (raw != "" and not barcode) or food.get("recipe", False) is not False:
        raise ValueError
    macros = {
        field: validated_non_negative_decimal(
            _number(food[key]),
            key,
            cast(models.DecimalField, PersonalFood._meta.get_field(field)),
        )
        for key, field in MACROS.items()
    }
    # The label is an arbitrary portion, not necessarily a mass or volume.
    # Store one unit as both the nutrient basis and the serving.
    product, created = PersonalFood.objects.get_or_create(
        owner=user,
        barcode=barcode,
        name=_label(food["name"]),
        serving_label=_label(food.get("serving", "1 serving")),
        size=1,
        size_unit=UNIT_UNIT,
        nutritional_info_size=1,
        nutritional_info_unit=UNIT_UNIT,
        **macros,
    )
    if created:
        return Serving.objects.create(
            food=product, serving_size=1, serving_unit=UNIT_UNIT
        )
    return product.servings.get()


def _entry_day(
    user: User, when: date, source_plan_id: int | None = None
) -> Day:
    """Resolve an existing day without locking its plan ahead of the source."""
    try:
        return Day.objects.get(plan__user=user, day=when)
    except Day.DoesNotExist:
        return ensure_day(user, when, source_plan_id=source_plan_id)


def _locked_destination(
    user: User, using: str, target: int, original: int | None = None
) -> Day:
    """Recheck the destination owner under the combined plan and day locks."""
    day_ids = (target,) if original is None else (original, target)
    locks = lock_plan_aggregate_rows(using=using, day_ids=day_ids)
    try:
        day = locks.days_by_pk[target]
        if day.plan.user_id != user.pk:
            raise DiaryConflict
        return day
    finally:
        locks.clear_markers()


def _locked_item(
    user: User, data: dict[str, Any], when: date | None, using: str
) -> tuple[Intake, Day]:
    """Lock old and new aggregate owners before checking the intake revision."""
    items = Intake.objects.using(using).filter(
        pk=_pk(data["id"]), day__plan__user=user
    )
    # Pin the original day through calendar creation. If another writer moved
    # the intake, reject it below rather than locking a third plan out of order.
    original, plan_id = items.values_list("day_id", "day__plan_id").get()
    target = original if when is None else _entry_day(user, when, plan_id).pk
    day = _locked_destination(user, using, target, original)
    item = items.select_for_update(of=("self",)).get(day_id=original)
    if item.updated_at.isoformat() != data["revision"]:
        raise DiaryConflict
    return item, day


def _entry_basis(
    user: User, data: dict[str, Any], when: date, using: str
) -> tuple[Intake, Intake | Serving, Day]:
    """Use locked history for edits and copies, the catalogue for new logs."""
    source_id = data.get("sourceId", "")
    revision = data.get("sourceRevision", "")
    if data.get("id", "") != "":
        if source_id != "" or revision != "":
            raise ValueError
        item, day = _locked_item(user, data, when, using)
        return item, item, day
    if data.get("revision", "") != "":
        raise ValueError
    if source_id != "" or revision != "":
        if not isinstance(revision, str) or not revision:
            raise ValueError
        source, day = _locked_item(
            user, {"id": source_id, "revision": revision}, when, using
        )
        return Intake(food_id=source.food_id), source, day
    day = _locked_destination(user, using, _entry_day(user, when).pk)
    serving = _serving(user, data["food"])
    return Intake(food=serving), serving, day


def _apply_nutrients(
    item: Intake, source: Intake | Serving, quantity: Decimal
) -> None:
    """Validate scaled totals before saving, even on SQLite without bounds."""
    basis = (source.num_servings or 1) if isinstance(source, Intake) else 1
    for field in NUTRIENT_LIST:
        value = getattr(source, field)
        if value is not None:
            total = (value * quantity / basis).quantize(Decimal("0.01"))
            cast(models.DecimalField, Intake._meta.get_field(field)).clean(
                total, None
            )
        else:
            total = None
        if isinstance(source, Intake):
            setattr(item, field, total)


def _entry_change(
    user: User, payload: dict[str, Any], using: str
) -> tuple[int, str]:
    """Apply diary writes through the same models and signals as the web app."""
    data = payload["entry"]
    if payload["action"] == "delete":
        item, _ = _locked_item(user, data, None, using)
        result = (item.pk, item.updated_at.isoformat())
        item.delete()
        return result
    when = diary_date(data["date"])
    meal = Intake.validate_meal(_label(data["meal"]))
    quantity = validated_positive_decimal(
        _number(data.get("quantity", 1)),
        "quantity",
        Intake._meta.get_field("num_servings"),
    )
    item, source, day = _entry_basis(user, data, when, using)
    _apply_nutrients(item, source, quantity)
    item.day = day
    item.meal = meal
    if isinstance(source, Intake):
        # On edits, source and item are the same locked object. Capture its
        # original quantity for the stock signal before replacing it.
        basis = (source.pk, source.num_servings or 1)
        item.num_servings = quantity
        setattr(item, "_stock_basis", basis)
        try:
            item.save(preserve_nutrients=True)
        finally:
            delattr(item, "_stock_basis")
    else:
        item.num_servings = quantity
        item.save()
    return item.pk, item.updated_at.isoformat()


def _authorized_owner(device: HealthSyncDevice, using: str) -> User:
    """Follow the same owner, device, grant lock order as credential rotation."""
    owner = lock_plan_owner(using=using, user_id=device.user_id)
    current = HealthSyncDevice.objects.select_for_update().get(
        pk=device.pk, user=owner, revoked_at=None, token_hash=device.token_hash
    )
    grant = HealthSyncGrant.objects.select_for_update().get(
        device=current, diary_consent=True
    )
    if (
        not owner.is_active
        or min(current.expires_at, grant.access_expires_at) <= timezone.now()
    ):
        raise PermissionError
    return owner


def mutate(device: HealthSyncDevice, data: dict[str, Any]) -> dict[str, str]:
    """Commit each change and its replay receipt together under the owner lock.

    Args:
        device: Authenticated renewable credential.
        data: A single JSON mutation.

    Returns:
        The same result on every identical retry.

    Raises:
        DiaryConflict: For a stale mutation or reused request key.
        ValueError: For invalid input.
    """
    if not isinstance(data["account"], str) or not isinstance(
        data["requestId"], str
    ):
        raise ValueError
    request_id = UUID(data["requestId"])
    if str(request_id) != data["requestId"].lower():
        raise ValueError
    if data["account"] != str(device.user_id):
        raise DiaryConflict
    digest = hashlib.sha256(
        json.dumps(data, sort_keys=True, allow_nan=False).encode()
    ).hexdigest()
    using = router.db_for_write(DiaryMutation, instance=device)
    with transaction.atomic(using=using):
        user = _authorized_owner(device, using)
        receipt = DiaryMutation.objects.filter(
            user=user, request_id=request_id
        ).first()
        if receipt is not None:
            if receipt.digest != digest:
                raise DiaryConflict
        else:
            if data["action"] == "measure":
                obj_id, revision = _measure(user, data["measurement"])
            else:
                obj_id, revision = _entry_change(user, data, using)
            receipt = DiaryMutation.objects.create(
                user=user,
                request_id=request_id,
                digest=digest,
                object_id=obj_id,
                revision=revision,
            )
        return {"id": str(receipt.object_id), "revision": receipt.revision}
