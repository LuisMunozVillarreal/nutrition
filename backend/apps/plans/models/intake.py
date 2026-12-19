"""Intake models module."""

from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from typing import Any, Iterator, cast

from django.apps import apps
from django.core.exceptions import PermissionDenied, ValidationError
from django.db import models, router, transaction
from django.utils import timezone

from apps.foods.models.nutrients import NUTRIENT_LIST, Nutrients
from apps.plans.locks import (
    PlanAggregateLocks,
    lock_plan_aggregate_rows,
    lock_plan_owner,
)


class PurchaseOwnershipError(ValidationError, PermissionDenied):
    """Keep diary validation errors while denying late admin writes with 403."""


class _IntakeOwnerChanged(Exception):
    """Signal that provisional day locks missed the authoritative owner."""


@dataclass
class IntakeDeletionLocks:
    """Rows locked before Django collects a bulk intake deletion."""

    using: str
    aggregate_locks: PlanAggregateLocks
    intakes: tuple[models.Model, ...]
    cupboard_locks: Any

    def covers(self, intake_id: int, day_id: int, using: str) -> bool:
        """Return whether this bundle owns the intake and its day locks.

        Args:
            intake_id (int): Intake primary key that must be covered.
            day_id (int): Parent day primary key that must be covered.
            using (str): Database alias on which locks must be held.

        Returns:
            bool: Whether this bundle covers the requested hierarchy.
        """
        return (
            self.using == using
            and any(intake.pk == intake_id for intake in self.intakes)
            and self.aggregate_locks.covers_days((day_id,), using)
        )


_active_intake_deletion_locks: ContextVar[IntakeDeletionLocks | None] = (
    ContextVar("active_intake_deletion_locks", default=None)
)


def get_intake_deletion_locks() -> IntakeDeletionLocks | None:
    """Return the deletion lock bundle active in the current execution context.

    Returns:
        IntakeDeletionLocks | None: Active lock bundle, if any.
    """
    return _active_intake_deletion_locks.get()


@contextmanager
def activate_intake_deletion_locks(
    locks: IntakeDeletionLocks,
) -> Iterator[None]:
    """Expose pre-collector locks to intake deletion signal handlers.

    Args:
        locks (IntakeDeletionLocks): Bundle held by the outer transaction.
    """
    from apps.foods.cupboard_locks import activate_cupboard_item_locks

    token = _active_intake_deletion_locks.set(locks)
    try:
        with activate_cupboard_item_locks(locks.cupboard_locks):
            yield
    finally:
        _active_intake_deletion_locks.reset(token)


def lock_intake_deletion_rows(
    targets: models.QuerySet,
    using: str,
    cupboard_item_ids: tuple[int, ...] = (),
    aggregate_locks: PlanAggregateLocks | None = None,
) -> IntakeDeletionLocks:
    """Lock all target plans, days, and intakes in canonical PK order.

    Args:
        targets (models.QuerySet): Complete affected intake selection.
        using (str): Database alias used by the deletion.
        cupboard_item_ids: Additional stock rows reached by an outer
            serving or food cascade.
        aggregate_locks: Complete calendar locks already held by a cascade.

    Returns:
        IntakeDeletionLocks: Locked hierarchy exposed to collector signals.
    """
    target_rows = list(targets.order_by().values_list("pk", "day_id"))
    intake_ids = tuple(sorted(row[0] for row in target_rows))
    day_ids = tuple(sorted({row[1] for row in target_rows}))
    if aggregate_locks is None:
        aggregate_locks = lock_plan_aggregate_rows(
            using=using, day_ids=day_ids
        )
    intakes = tuple(
        intake
        for intake in targets.model.objects.select_for_update(of=("self",))
        .using(using)
        .filter(pk__in=intake_ids)
        .order_by("pk")
    )
    consumption_model = apps.get_model("foods", "CupboardItemConsumption")
    all_cupboard_item_ids = set(cupboard_item_ids)
    all_cupboard_item_ids.update(
        consumption_model.objects.using(using)
        .filter(intake_id__in=intake_ids)
        .values_list("item_id", flat=True)
    )
    from apps.foods.cupboard_locks import lock_cupboard_items

    cupboard_locks = lock_cupboard_items(all_cupboard_item_ids, using)
    return IntakeDeletionLocks(using, aggregate_locks, intakes, cupboard_locks)


def writes_relation(kwargs: dict[str, Any], field: str) -> bool:
    """Check the effective field set without consuming a caller's iterator.

    Args:
        kwargs: Save options forwarded to Django.
        field: Foreign key name.

    Returns:
        Whether Django will write the relation.
    """
    if kwargs.get("update_fields") is None:
        return True
    fields = kwargs["update_fields"] = frozenset(kwargs["update_fields"])
    return not fields.isdisjoint({field, f"{field}_id"})


def validate_intake_owner(
    intakes: models.QuerySet, user_id: int, field: str
) -> None:
    """Keep private labels and linked purchases in their original account.

    Args:
        intakes: Persisted entries affected by the move.
        user_id: Destination owner.
        field: Parent relation to flag in the admin form.

    Raises:
        ValidationError: If a transfer would expose private food or stock.
    """
    if (
        intakes.filter(food__food__personalfood__isnull=False)
        .exclude(food__food__personalfood__owner_id=user_id)
        .exists()
    ):
        raise ValidationError({field: "Serving not found"})
    if (
        intakes.filter(cupboard_item_consumption__isnull=False)
        .exclude(day__plan__user_id=user_id)
        .exists()
    ):
        raise ValidationError(
            {field: "Cannot transfer entries linked to cupboard stock"}
        )


def _restore_omitted_relations(
    intake: "Intake",
    previous: "Intake | None",
    locks: PlanAggregateLocks,
    kwargs: dict[str, Any],
) -> None:
    """Use the pair Django will persist when only one relation is written."""
    if previous is None:
        return
    if not writes_relation(kwargs, "day"):
        intake.day = locks.days_by_pk[previous.day_id]
    if not writes_relation(kwargs, "food"):
        intake.food_id = previous.food_id


def lock_intake_cupboard_rows(
    intake: "Intake", previous: "Intake | None", using: str
) -> Any:
    """Discover and globally lock an intake write's old and new stock rows.

    Args:
        intake: Pending intake values, including the destination food and day.
        previous: Authoritative locked row before this write, when updating.
        using: Database alias on which rows must be locked.

    Returns:
        A scoped bundle containing every old and destination cupboard row.

    Raises:
        ValidationError: If the source purchase or destination serving is
            unavailable to its respective owner.
    """
    consumption_model = apps.get_model("foods", "CupboardItemConsumption")
    item_model = apps.get_model("foods", "CupboardItem")
    item_ids = set()
    # A diary copy reads the original purchase even if it is finished. Lock
    # it together with the destination, never separately in source order.
    basis = getattr(intake, "_stock_basis", None)
    source_id = (
        basis[0] if basis is not None else getattr(previous, "pk", None)
    )
    source_item_id = None
    if source_id is not None:
        source_item_id = (
            consumption_model.objects.using(using)
            .filter(intake_id=source_id)
            .values_list("item_id", flat=True)
            .first()
        )
        if source_item_id is not None:
            item_ids.add(source_item_id)
    if intake.food_id is not None:
        # Use the locked destination plan and the stored serving, not either
        # caller-supplied relation, before calculating stock or nutrients.
        owner_id = intake.day.plan.user_id
        serving_model = apps.get_model("foods", "Serving")
        try:
            intake.food = (
                serving_model.visible_to(owner_id)
                .using(using)
                .select_related("food")
                .get(pk=intake.food_id)
            )
        except serving_model.DoesNotExist as error:
            raise ValidationError({"food": "Serving not found"}) from error
        candidate_id = (
            item_model.objects.using(using)
            .filter(
                food_id=intake.food.food_id,
                finished=False,
                owner_id=owner_id,
            )
            .order_by("pk")
            .values_list("pk", flat=True)
            .first()
        )
        if candidate_id is not None:
            item_ids.add(candidate_id)
    from apps.foods.cupboard_locks import lock_cupboard_items

    locks = lock_cupboard_items(item_ids, using)
    # A move can change the destination owner. Only the locked original day
    # can authorize removing the old link, including when food is cleared.
    if previous is not None and source_item_id is not None:
        source = locks.items_by_pk.get(source_item_id)
        if source is None or source.owner_id != previous.day.plan.user_id:
            raise PurchaseOwnershipError("Cupboard item not found")
    return locks


class IntakeQuerySet(models.QuerySet):
    """QuerySet that locks the complete intake hierarchy before collection."""

    def delete(self) -> tuple[int, dict[str, int]]:
        """Delete selected intakes under canonical pre-collector locks.

        Returns:
            tuple[int, dict[str, int]]: Total and per-model deletion counts.
        """
        using = self.db
        with transaction.atomic(using=using):
            locks = lock_intake_deletion_rows(self, using)
            try:
                with activate_intake_deletion_locks(locks):
                    return super().delete()
            finally:
                locks.aggregate_locks.clear_markers()


class IntakeManager(
    models.Manager.from_queryset(IntakeQuerySet)  # type: ignore[misc]
):
    """Manager exposing deletion-safe intake querysets."""


@contextmanager
def calendar_deletion(
    targets: models.QuerySet,
    using: str,
    *,
    measurement_owner_id: int | None = None,
) -> Iterator[None]:
    """Lock calendar roots and deactivate their imports before collection.

    Args:
        targets: Day, WeekPlan or Measurement roots in an outer transaction.
        using: Database alias for the entire deletion.
        measurement_owner_id: Required owner for a user-requested measurement
            deletion, including every week it would remove.

    Raises:
        Measurement.DoesNotExist: If the caller cannot delete the whole tree.
    """
    day_model = apps.get_model("plans", "Day")
    plan_model = apps.get_model("plans", "WeekPlan")
    measurement_model = apps.get_model("measurements", "Measurement")
    intake_model = apps.get_model("plans", "Intake")
    import_model = apps.get_model("health_sync", "ActivityImport")
    roots = targets.order_by().values("pk")
    if targets.model is day_model:
        days = day_model.objects.using(using).filter(pk__in=roots)
        plans = plan_model.objects.using(using).filter(
            pk__in=days.values("plan_id")
        )
    else:
        plans = plan_model.objects.using(using).filter(
            **(
                {"measurement_id__in": roots}
                if targets.model is measurement_model
                else {"pk__in": roots}
            )
        )
        days = day_model.objects.using(using).filter(
            plan_id__in=plans.values("pk")
        )
    owner_ids = set(plans.values_list("user_id", flat=True))
    if targets.model is measurement_model:
        owner_ids.update(targets.values_list("user_id", flat=True))
    # Lock the complete sorted owner set before any root, aggregate, import or
    # collector write. Bulk deletes must not acquire owners per child signal.
    for owner_id in sorted(owner_ids):
        lock_plan_owner(using=using, user_id=owner_id)
    if targets.model is measurement_model:
        measurements = targets.select_for_update(of=("self",)).order_by("pk")
        if measurement_owner_id is None:
            list(measurements)
        else:
            measurements.get(user_id=measurement_owner_id)
    locks = lock_plan_aggregate_rows(
        using=using,
        plan_ids=plans.values_list("pk", flat=True),
        day_ids=days.values_list("pk", flat=True),
    )
    try:
        # A transferred week can retain the original owner's measurement.
        # Only the locked rows, not the provisional owner set, authorize it.
        if measurement_owner_id is not None and any(
            plan.user_id != measurement_owner_id for plan in locks.plans
        ):
            raise measurement_model.DoesNotExist
        intake_locks = lock_intake_deletion_rows(
            intake_model.objects.using(using).filter(
                day_id__in=locks.days_by_pk
            ),
            using,
            aggregate_locks=locks,
        )
        # Only calendar-root deletions claim manual ownership. Importer
        # relocation deletes an Exercise directly and never enters here.
        import_model.objects.using(using).filter(
            exercise__day_id__in=locks.days_by_pk,
        ).update(is_active=False, updated_at=timezone.now())
        with activate_intake_deletion_locks(intake_locks):
            yield
    finally:
        locks.clear_markers()


class IntakeCascadeQuerySet(models.QuerySet):
    """QuerySet that prelocks intakes reached through plan/day cascades."""

    def delete(self) -> tuple[int, dict[str, int]]:
        """Delete roots after locking every cascaded intake hierarchy.

        Returns:
            tuple[int, dict[str, int]]: Total and per-model deletion counts.
        """
        using = self.db
        with transaction.atomic(using=using):
            with calendar_deletion(self, using):
                return super().delete()


class IntakeCascadeManager(
    models.Manager.from_queryset(IntakeCascadeQuerySet)  # type: ignore[misc]
):
    """Manager exposing intake-safe plan/day cascade deletion."""


class IntakeCascadeDeletionMixin:
    """Prelock cascaded intakes for direct plan/day instance deletion."""

    def delete(
        self,
        *args: Any,
        measurement_owner_id: int | None = None,
        **kwargs: Any,
    ) -> tuple[int, dict[str, int]]:
        """Delete this root under the same locks as its custom queryset.

        Args:
            args (Any): Positional arguments forwarded to Django deletion.
            measurement_owner_id: Caller requesting a measurement cascade.
            kwargs (Any): Keyword arguments forwarded to Django deletion.

        Returns:
            tuple[int, dict[str, int]]: Total and per-model deletion counts.
        """
        instance = cast(models.Model, self)
        model = type(instance)
        using = kwargs.get("using") or router.db_for_write(
            model, instance=instance
        )
        manager = cast(Any, model).objects
        with transaction.atomic(using=using):
            targets = manager.using(using).filter(pk=instance.pk)
            with calendar_deletion(
                targets, using, measurement_owner_id=measurement_owner_id
            ):
                return models.Model.delete(instance, *args, **kwargs)


class Intake(Nutrients):
    """Intake models class."""

    objects = IntakeManager()

    _caller_day: models.Model | None = None
    _nutrition_day_ids: tuple[int, ...] = ()
    _nutrition_locks: Any = None

    day = models.ForeignKey(
        "plans.Day",
        on_delete=models.CASCADE,
        related_name="intakes",
    )

    food = models.ForeignKey(
        "foods.Serving",
        on_delete=models.CASCADE,
        default=None,
        null=True,
        blank=True,
        related_name="intakes",
    )

    num_servings = models.DecimalField(
        max_digits=10,
        decimal_places=1,
        default=1,
    )

    MEAL_BREAKFAST = "breakfast"
    MEAL_LUNCH = "lunch"
    MEAL_SNACK = "snack"
    MEAL_DINNER = "dinner"
    MEAL_CHOICES = (
        (MEAL_BREAKFAST, MEAL_BREAKFAST.title()),
        (MEAL_LUNCH, MEAL_LUNCH.title()),
        (MEAL_SNACK, MEAL_SNACK.title()),
        (MEAL_DINNER, MEAL_DINNER.title()),
    )

    meal = models.CharField(
        max_length=20,
        choices=MEAL_CHOICES,
    )

    MEAL_ORDER = {
        MEAL_BREAKFAST: 0,
        MEAL_LUNCH: 1,
        MEAL_SNACK: 2,
        MEAL_DINNER: 3,
    }

    meal_order = models.PositiveIntegerField(
        editable=False,
    )

    @classmethod
    def validate_meal(cls, meal: str) -> str:
        """Validate and normalize a user-supplied meal token.

        Args:
            meal (str): The caller-provided meal label.

        Returns:
            str: Normalized meal token.

        Raises:
            ValueError: If the meal is not a supported canonical value.
        """
        normalized = meal.strip()
        if normalized not in cls.MEAL_ORDER:
            raise ValueError(
                "meal must be one of: "
                + ", ".join(meal for meal, _ in cls.MEAL_CHOICES)
            )
        return normalized

    @classmethod
    def meal_order_for(cls, meal: str) -> int:
        """Return the canonical sort order for a validated meal.

        Args:
            meal (str): Meal token to map.

        Returns:
            int: Meal order index.

        Raises:
            ValueError: If the meal is unsupported.
        """
        return cls.MEAL_ORDER[cls.validate_meal(meal)]

    notes = models.TextField(
        blank=True,
    )

    processed = models.BooleanField(
        default=True,
        editable=False,
        help_text="Indicates whether the intake's notes have been processed.",
    )

    def __str__(self) -> str:
        """Get string representation of the object.

        Returns:
            str: string representation of the object.
        """
        if self.food:
            # Admin cascade previews bypass the intake editor's queryset.
            if hasattr(self.food.food, "personalfood"):
                return f"{self.day} - Private serving - {self.meal.title()}"
            return (
                f"{str(self.day)} - {str(self.food)} - {self.meal.title()} -"
                f" {self.food.serving_size} ({self.food.serving_unit})"
            )

        return f"{str(self.day)} - {self.meal.title()} (No processed)"

    def _lock_write_rows(self, using: str) -> "Intake | None":
        """Lock aggregate owners before an existing intake, in that order.

        Every intake write uses the global lock order ``WeekPlan`` then ``Day``
        (ascending primary key within each model), then ``Intake``. The day lock
        serializes creates, for which no intake row exists yet, and remains held
        while signals update cupboard state and recompute day/plan state.

        Args:
            using (str): database alias used by the write.

        Returns:
            Intake | None: locked persisted intake for an update, if any.
        """
        intake_model = type(self)
        was_adding = self._state.adding
        previous_day_id = None
        if self.pk is not None:
            previous_day_id = (
                intake_model.objects.using(using)
                .filter(pk=self.pk)
                .values_list("day_id", flat=True)
                .first()
            )

        day_ids = {self.day_id}
        if previous_day_id is not None:
            day_ids.add(previous_day_id)

        aggregate_locks = lock_plan_aggregate_rows(
            using=using, day_ids=day_ids
        )
        locked_days = aggregate_locks.days_by_pk
        if self._caller_day is None:
            self._caller_day = self._state.fields_cache.get("day")
        self.day = locked_days[self.day_id]
        self._nutrition_day_ids = tuple(sorted(day_ids))
        self._nutrition_locks = aggregate_locks

        if previous_day_id is None:
            if not was_adding:
                raise intake_model.DoesNotExist(
                    "Intake was deleted before this write acquired its locks"
                )
            return None
        previous = (
            intake_model.objects.select_for_update(of=("self",))
            .using(using)
            .get(pk=self.pk)
        )
        if previous.day_id not in day_ids:
            raise _IntakeOwnerChanged
        previous.day = locked_days[previous.day_id]
        return previous

    def _clear_write_locks(self) -> None:
        """Clear every transaction-scoped aggregate marker after an attempt."""
        if self._nutrition_locks is not None:
            self._nutrition_locks.clear_markers()
        self._nutrition_locks = None
        self._nutrition_day_ids = ()

    def _write_alias(
        self, args: tuple[Any, ...], kwargs: dict[str, Any]
    ) -> str:
        """Require explicit save options before routing or checking relations."""
        if args:
            raise TypeError("Intake.save() requires keyword arguments")
        return kwargs.get("using") or router.db_for_write(
            type(self), instance=self
        )

    def save(
        self, *args: Any, preserve_nutrients: bool = False, **kwargs: Any
    ) -> None:
        """Atomically save an intake and all of its derived effects.

        Args:
            args (list): arguments.
            preserve_nutrients: Persist an already scaled, locked intake
                snapshot instead of deriving totals from today's serving.
            kwargs (dict): keyword arguments.

        Raises:
            TypeError: If deprecated positional save arguments are supplied.
            RuntimeError: If an outer transaction must be retried after a
                concurrent owner change, or the bounded retry is exhausted.
        """
        using = self._write_alias(args, kwargs)
        entered_in_atomic = transaction.get_connection(using).in_atomic_block
        for attempt in range(3):
            try:
                with transaction.atomic(using=using):
                    previous = self._lock_write_rows(using)
                    _restore_omitted_relations(
                        self, previous, self._nutrition_locks, kwargs
                    )
                    cupboard_locks = lock_intake_cupboard_rows(
                        self, previous, using
                    )
                    self.meal = self.validate_meal(self.meal)
                    self.meal_order = self.meal_order_for(self.meal)

                    if previous is not None and self.food is None:
                        removed_food_without_macro_edits = (
                            previous.food_id is not None
                            and all(
                                (getattr(self, nutrient) or 0)
                                == (getattr(previous, nutrient) or 0)
                                for nutrient in NUTRIENT_LIST
                            )
                        )
                        if removed_food_without_macro_edits:
                            for nutrient in NUTRIENT_LIST:
                                setattr(self, nutrient, 0)

                    self.processed = self.food is not None or any(
                        (getattr(self, nutrient) or 0) != 0
                        for nutrient in NUTRIENT_LIST
                    )

                    if self.food and not preserve_nutrients:
                        for nutrient in NUTRIENT_LIST:
                            value = getattr(self.food, nutrient) or 0
                            setattr(self, nutrient, value * self.num_servings)

                    from apps.foods.cupboard_locks import (
                        activate_cupboard_item_locks,
                    )

                    with activate_cupboard_item_locks(cupboard_locks):
                        if preserve_nutrients:
                            # Both sodium and salt are already snapshotted.
                            # Keep Django signals but skip Nutrients.save's
                            # conversion from the rounded salt value.
                            models.Model.save(self, *args, **kwargs)
                        else:
                            super().save(*args, **kwargs)
                break
            except _IntakeOwnerChanged as error:
                if entered_in_atomic or attempt == 2:
                    raise RuntimeError(
                        "Intake owner changed while acquiring locks; retry the "
                        "outer transaction"
                    ) from error
            finally:
                self._clear_write_locks()
        else:  # pragma: no cover - the bounded loop always breaks or raises
            raise RuntimeError("intake lock retry exhausted")
        self._caller_day = None

    def delete(self, *args: Any, **kwargs: Any) -> tuple[int, dict[str, int]]:
        """Delete an intake and its aggregate/cupboard effects atomically.

        Args:
            args (list): arguments.
            kwargs (dict): keyword arguments.

        Returns:
            tuple[int, dict[str, int]]: Django deletion result.
        """
        using = kwargs.get("using") or router.db_for_write(
            type(self), instance=self
        )
        targets = type(self).objects.using(using).filter(pk=self.pk)
        with transaction.atomic(using=using):
            locks = lock_intake_deletion_rows(targets, using)
            try:
                with activate_intake_deletion_locks(locks):
                    return super().delete(*args, **kwargs)
            finally:
                locks.aggregate_locks.clear_markers()


class IntakePicture(models.Model):
    """IntakePicture models class."""

    intake = models.ForeignKey(
        Intake,
        on_delete=models.CASCADE,
        related_name="pictures",
    )

    description = models.CharField(
        max_length=255,
        blank=True,
    )

    notes = models.TextField(
        blank=True,
    )

    picture = models.ImageField(
        upload_to="intake_pictures",
    )
