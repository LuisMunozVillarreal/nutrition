"""admin config for servings module."""

from typing import Any

from django import forms
from django.contrib import admin
from django.db.models import QuerySet
from django.http import HttpRequest

from apps.libs.admin import round_field
from apps.plans.admin.day import IntakeInline

from ..models import Serving


class ServingForm(forms.ModelForm):
    """Validate posted food IDs against the persisted serving's scope."""

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        field = self.fields.get("food")
        if isinstance(field, forms.ModelChoiceField):
            field.queryset = self.instance.parent_choices()


@admin.register(Serving)
class ServingAdmin(admin.ModelAdmin):
    """ServingAdmin class."""

    form = ServingForm
    ordering = ("pk",)

    inlines = [
        IntakeInline,
    ]

    search_fields = [
        "food__brand",
        "food__name",
        "food__tags__name",
        "serving_size",
        "serving_unit",
    ]

    list_display = [
        "id",
        "food__brand",
        "food__name",
        "serving_size",
        "serving_unit",
        round_field("energy_kcal"),
        round_field("protein_g"),
        round_field("fat_g"),
        round_field("carbs_g"),
    ]

    def get_queryset(self, request: HttpRequest) -> QuerySet:
        """Limit serving edits and autocomplete results to visible labels.

        Args:
            request: Admin request.

        Returns:
            Shared servings and the editor's own private servings.
        """
        return Serving.visible_to(request.user.pk).order_by("pk")

    def has_add_permission(self, request: HttpRequest) -> bool:
        """Get whether it has add permission.

        Overriden to prevent Servings being added from the admin panel.

        Args:
            request (request): user request.

        Returns:
            bool: whether it has add permission.
        """
        # pylint: disable=unused-argument

        return False


class ServingInline(admin.TabularInline):
    """ServingInline admin class."""

    model = Serving
    show_change_link = True
    extra = 0

    list_fields = [
        "serving_size",
        "serving_unit",
        "energy_kcal",
        "protein_g",
        "fat_g",
        "carbs_g",
    ]

    fields = [
        "serving_size",
        "serving_unit",
        "energy_kcal",
        "protein_g",
        "fat_g",
        "carbs_g",
    ]
