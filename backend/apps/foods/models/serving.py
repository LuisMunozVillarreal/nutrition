"""Serving model module."""

from decimal import Decimal
from typing import Any

from django.core.exceptions import ValidationError
from django.core.validators import MinValueValidator
from django.db import models, router, transaction
from django.db.models.signals import pre_delete
from django.dispatch import receiver

from apps.libs.utils import round_no_trailing_zeros

from ..deletion import NutritionDeletionManager, NutritionDeletionMixin
from .food import Food, PersonalFood
from .nutrients import NUTRIENT_LIST, Nutrients
from .product import FoodProduct
from .units import UNIT_CHOICES, UNIT_CONTAINER, UNIT_GRAM, UNIT_SERVING, UREG


class Serving(NutritionDeletionMixin, Nutrients):
    """Serving model class."""

    objects = NutritionDeletionManager()

    food = models.ForeignKey(
        "foods.Food",
        on_delete=models.CASCADE,
        related_name="servings",
    )

    serving_size = models.DecimalField(
        max_digits=10,
        decimal_places=1,
        validators=[MinValueValidator(Decimal("0"))],
        default=100,
        help_text=(
            "Size is the amount of units in the serving. For example, if the "
            "unit is grams and the size is 100, it means 100g. When the "
            "serving unit and the food size unit is the same, then the "
            "size of the serving is the same as the size of the food. "
            "However, when the unit of the serving is 'container' or "
            "'serving', then the size will most certainly differ from the "
            "size, e.g.: size 1 unit container sizes 320g."
        ),
    )

    serving_unit = models.CharField(
        max_length=20,
        choices=UNIT_CHOICES,
        default=UNIT_GRAM,
    )

    @classmethod
    def visible_to(cls, user_id: int | None) -> models.QuerySet["Serving"]:
        """Include shared servings and only the current user's private labels.

        Args:
            user_id: Authenticated account ID, or None for shared foods only.

        Returns:
            Servings that may be selected for this user's intakes.
        """
        return cls.objects.filter(
            models.Q(food__personalfood__isnull=True)
            | models.Q(food__personalfood__owner_id=user_id)
        )

    def parent_choices(
        self, using: str | None = None
    ) -> models.QuerySet[Food]:
        """Keep each private serving attached to its original label.

        Args:
            using: Database alias for both sides of the move.

        Returns:
            Shared foods for catalogue edits, or the original private food.
        """
        foods = Food.objects.using(using)
        current = (
            type(self)
            .objects.using(using)
            .filter(pk=self.pk)
            .values_list("food__personalfood__pk", flat=True)
            .first()
        )
        if current is None:
            return foods.filter(personalfood__isnull=True)
        return foods.filter(pk=current)

    def __str__(self) -> str:
        """Get string representation of the object.

        Returns:
            str: string representation of the object.
        """
        res = f"{self.food} - {self.serving_size}"
        if self.serving_unit in (UNIT_CONTAINER, UNIT_SERVING):
            res += " "
        res += self.serving_unit

        if self.serving_unit in (UNIT_CONTAINER, UNIT_SERVING):
            res += f" ({round_no_trailing_zeros(self.size)}{self.size_unit})"

        return res

    @property
    def size(self) -> Decimal:
        """Get the size of the serving.

        Returns:
            Decimal: the size of the serving.
        """
        if self.serving_unit == UNIT_CONTAINER:
            return Decimal(self.food.size)

        if self.serving_unit == UNIT_SERVING:
            return Decimal(self.food.size) / self.food.num_servings

        # pylint: disable=fixme
        # TODO: if self.unit != self.food.size_unit, the self.size of
        # self.unit needs to be converted to self.food.size_unit first
        # - This might be related to why the `get_portion_for` function is
        #   so convoluted.
        # pylint: enable=fixme
        return Decimal(self.serving_size)

    @property
    def size_unit(self) -> str:
        """Get the size unit of the serving.

        Returns:
            str: the size unit of the serving.
        """
        return self.food.size_unit

    def get_portion_for(self, food: Food, nutrient: str) -> Decimal:
        """Get portion of nutrient for the given food.

        Args:
            food (Food): food to get the nutrient from.
            nutrient (str): nutrient name.

        Returns:
            Decimal: proportion.
        """
        # pylint: disable=fixme
        # TODO: Refactor this unintelligible function
        # pylint: enable=fixme
        value = getattr(food, nutrient) or 0

        unit = self.serving_unit
        size = Decimal(food.nutritional_info_size)
        self_size: int | Decimal = self.serving_size
        if self.serving_unit == UNIT_CONTAINER:
            unit = self.food.size_unit
            size = Decimal(self.food.nutritional_info_size)
            self_size = self.food.size
        elif self.serving_unit == UNIT_SERVING:
            unit = self.food.size_unit
            if FoodProduct.objects.filter(pk=food.pk).exists():
                size = Decimal(self.food.nutritional_info_size)
                self_size = Decimal(self.food.size) / Decimal(
                    self.food.num_servings
                )
            else:
                size = Decimal(self.food.num_servings)

        if unit != food.nutritional_info_unit:
            new_size = UREG.Quantity(
                Decimal(str(food.nutritional_info_size))
            ) * UREG(food.nutritional_info_unit)
            new_size = new_size.to(unit).m
            size = Decimal(new_size)

        return value * self_size / size

    def save(self, *args: Any, **kwargs: Any) -> None:
        """Save instance into the db.

        Args:
            args (list): arguments.
            kwargs (dict): keyword arguments.

        Raises:
            ValidationError: If a move or addition violates label ownership.
        """
        using = kwargs.get("using") or router.db_for_write(
            type(self), instance=self
        )
        servings = type(self).objects.using(using)
        with transaction.atomic(using=using):
            if self.pk is not None and servings.filter(pk=self.pk).exists():
                if (
                    not self.parent_choices(using)
                    .filter(pk=self.food_id)
                    .exists()
                ):
                    raise ValidationError({"food": "Food not found"})
            # Serialize first-serving creation on the label, since there may
            # be no serving row to lock. Shared foods can have many servings.
            elif (
                PersonalFood.objects.using(using)
                .select_for_update()
                .filter(pk=self.food_id)
                .exists()
                and servings.filter(food_id=self.food_id).exists()
            ):
                raise ValidationError({"food": "Food not found"})

            for nutrient in NUTRIENT_LIST:
                value = getattr(self.food, nutrient)
                if value:
                    value = self.get_portion_for(self.food, nutrient)
                    setattr(self, nutrient, value)

            super().save(*args, **kwargs)


@receiver(pre_delete, sender=Serving)
def _protect_private_serving(
    instance: Serving,
    origin: models.Model | models.QuerySet,
    using: str,
    **kwargs: Any,
) -> None:
    """Reject standalone and queryset deletes, but not owner cascades.

    Args:
        instance: Serving collected for deletion.
        origin: Root instance or queryset passed to Django's collector.
        using: Database being modified.
        kwargs: Additional signal arguments.

    Raises:
        ProtectedError: If the parent label would lose its serving.
    """
    root = (
        origin.model if isinstance(origin, models.QuerySet) else type(origin)
    )
    if (
        root is Serving
        and Serving.objects.using(using)
        .filter(pk=instance.pk, food__personalfood__isnull=False)
        .exists()
    ):
        raise models.ProtectedError(
            "A personal food requires its serving.", {instance}
        )
