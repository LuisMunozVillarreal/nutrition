"""Intake admin config module."""

import copy
import datetime
from typing import Any, Dict

from django import forms
from django.contrib import admin, messages
from django.contrib.admin.options import BaseModelAdmin
from django.db.models import F, Q, QuerySet
from django.http import HttpRequest, HttpResponse, HttpResponseRedirect

from apps.foods.models import CupboardItemConsumption, Serving
from apps.foods.signals.handlers.cupboard import (
    CupboardItemConsumptionTooBigError,
)
from apps.libs.admin import atomic_delete_selected, round_field

from ..models import Day, Intake, IntakePicture
from ..models.intake import IntakeCascadeDeletionMixin


class IntakePictureInline(admin.TabularInline):
    """Intake picture inline class."""

    model = IntakePicture
    extra = 0
    show_change_link = True


class IntakeForm(forms.ModelForm):
    """Check the destination day even when the editor owns the label."""

    def clean(self) -> dict[str, Any]:
        """Reject mismatched pairs before standalone or inline saves.

        Returns:
            Validated intake fields.
        """
        super().clean()
        data = self.cleaned_data
        day, serving = data.get("day"), data.get("food")
        if (
            day
            and serving
            and not Serving.visible_to(day.plan.user_id)
            .filter(pk=serving.pk)
            .exists()
        ):
            self.add_error("food", "Serving not found")
        return data


class IntakeAccessMixin(BaseModelAdmin):
    """Apply the same private serving policy to every intake editor."""

    form = IntakeForm

    def get_queryset(self, request: HttpRequest) -> QuerySet:
        """Exclude intakes whose labels the editor cannot see.

        Args:
            request: Admin request.

        Returns:
            Visible intakes, including manual entries.
        """
        visible = Serving.visible_to(request.user.pk)
        return (
            super()
            .get_queryset(request)
            .filter(Q(food__isnull=True) | Q(food__in=visible))
        )

    def get_field_queryset(
        self, db: str | None, db_field: Any, request: HttpRequest
    ) -> QuerySet | None:
        """Apply autocomplete visibility to submitted IDs as well.

        Args:
            db: Database alias.
            db_field: Relationship being edited.
            request: Admin request.

        Returns:
            Visible servings or the default choices for other fields.
        """
        if db_field.name == "food":
            return Serving.visible_to(request.user.pk).using(db)
        return super().get_field_queryset(db, db_field, request)


@admin.register(Intake)
class IntakeAdmin(IntakeAccessMixin, admin.ModelAdmin):
    """Intake admin class."""

    actions = [atomic_delete_selected]

    # pylint: disable=duplicate-code

    inlines = [
        IntakePictureInline,
    ]

    ordering = [
        "-day__plan",
        "-day__day",
        "-meal_order",
    ]

    autocomplete_fields = [
        "food",
    ]

    list_filter = [
        "processed",
    ]

    list_display = [
        "id",
        "day",
        "food",
        round_field("num_servings"),
        "meal",
        "processed",
        round_field("energy_kcal"),
        round_field("fat_g"),
        round_field("carbs_g"),
        round_field("protein_g"),
        "created_at",
    ]

    fields = [
        "day",
        "food",
        "num_servings",
        "meal",
        "notes",
        "processed",
        "energy_kcal",
        "fat_g",
        "carbs_g",
        "protein_g",
        "created_at",
    ]

    readonly_fields = [
        "processed",
        "energy_kcal",
        "fat_g",
        "carbs_g",
        "protein_g",
        "created_at",
    ]

    def has_delete_permission(
        self, request: HttpRequest, obj: Intake | None = None
    ) -> bool:
        """Reject invalid calendar selections before admin logs deletions.

        Args:
            request: Admin request for the root of the cascade.
            obj: Intake visited by Django's deletion preview, if any.

        Returns:
            Whether this deletion can proceed to the locked model check.
        """
        view = getattr(request.resolver_match, "func", None)
        root = getattr(view, "model_admin", self).model
        if (
            obj is not None
            and issubclass(root, (Intake, IntakeCascadeDeletionMixin))
            and CupboardItemConsumption.objects.filter(intake=obj)
            .exclude(item__owner_id=F("intake__day__plan__user_id"))
            .exists()
        ):
            return False
        return super().has_delete_permission(request, obj)

    def get_changeform_initial_data(self, request: HttpRequest) -> Dict:
        """Get initial data for the change form.

        Args:
            request (HttpRequest): request object.

        Returns:
            dict: initial data.
        """
        res: Dict[str, Any] = {}

        # Day
        day = Day.objects.filter(day=datetime.date.today()).first()
        if day:
            res["day"] = day.id

        # Meal
        time = datetime.datetime.now().time()
        if datetime.time(8) < time < datetime.time(12):
            res["meal"] = Intake.MEAL_BREAKFAST
        elif datetime.time(12) <= time < datetime.time(15):
            res["meal"] = Intake.MEAL_LUNCH
        elif datetime.time(15) <= time < datetime.time(20):
            res["meal"] = Intake.MEAL_SNACK
        else:
            res["meal"] = Intake.MEAL_DINNER

        return res

    def changeform_view(
        self,
        request: HttpRequest,
        object_id: str | None = None,
        form_url: str = "",
        extra_context: Dict[str, Any] | None = None,
    ) -> HttpResponse:
        """Change view.

        Overriden to manage CupboardItemConsumptionTooBigError exceptions.

        Args:
            request (HttpRequest): request object.
            object_id (str | None): object id.
            form_url (str): form url.
            extra_context (Dict[str, Any]): extra context.

        Returns:
            HttpResponse: if the request is valid, or
            HttpResponseRedirect: redirect response.
        """
        try:
            return super().changeform_view(
                request, object_id, form_url, extra_context
            )
        except CupboardItemConsumptionTooBigError:
            self.message_user(
                request,
                "Intake can't be bigger than the cupboard item's quantity.",
                level=messages.ERROR,
            )
            return HttpResponseRedirect(request.path)


class IntakeInlineBase(IntakeAccessMixin):
    """Intake inline class."""

    # pylint: disable=too-few-public-methods

    model = Intake
    extra = 0
    show_change_link = True

    autocomplete_fields = [
        "food",
    ]

    ordering = [
        "-day__plan",
        "-day__day",
        "meal_order",
    ]
    fields = copy.deepcopy(IntakeAdmin.fields)
    readonly_fields = copy.deepcopy(IntakeAdmin.readonly_fields)
