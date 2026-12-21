"""admin config for servings module."""

from typing import Any, Sequence

from django import forms
from django.contrib import admin
from django.core.exceptions import PermissionDenied
from django.db.models import QuerySet
from django.http import HttpRequest

from apps.libs.admin import round_field
from apps.plans.admin.day import IntakeInline

from ..models import Food, Serving


class ServingForm(forms.ModelForm):
    """Only allow shared foods as targets for catalogue edits."""

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        field = self.fields.get("food")
        if isinstance(field, forms.ModelChoiceField):
            field.queryset = Food.objects.filter(personalfood__isnull=True)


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

    def has_change_permission(
        self, request: HttpRequest, obj: Serving | None = None
    ) -> bool:
        """Keep reviewed servings read-only even for their owner.

        Args:
            request: Admin request.
            obj: Serving being edited, if any.

        Returns:
            Whether the editor can change this catalogue serving.
        """
        if obj is not None and obj.is_private():
            return False
        return super().has_change_permission(request, obj)

    def get_deleted_objects(
        self, objs: Sequence[Serving] | QuerySet, request: HttpRequest
    ) -> tuple[list[str], dict[str, int], set[str], list[str]]:
        """Block private serving deletes without denying account cascades.

        Args:
            objs: Servings selected for individual or bulk deletion.
            request: Admin request.

        Returns:
            Django's deletion preview for shared servings.

        Raises:
            PermissionDenied: If the selection includes a private serving.
        """
        if Serving.objects.filter(
            pk__in=[obj.pk for obj in objs], food__personalfood__isnull=False
        ).exists():
            raise PermissionDenied
        return super().get_deleted_objects(objs, request)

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
