"""users app admin config module."""

from typing import Sequence

from django.contrib import admin
from django.db.models import QuerySet
from django.http import HttpRequest

from apps.foods.models.food import redact_food_labels
from apps.libs.admin import round_field

from .models import User


@admin.register(User)
class UserAdmin(admin.ModelAdmin):
    """UserAdmin class."""

    search_fields = [
        "first_name",
        "last_name",
    ]

    list_display = [
        "id",
        "full_name",
        "email",
        "date_of_birth",
        round_field("height"),
    ]

    def get_deleted_objects(
        self, objs: Sequence[User] | QuerySet, request: HttpRequest
    ) -> tuple[list[str], dict[str, int], set[str], list[str]]:
        """Hide food labels while Django formats the account cascade.

        Args:
            objs: Accounts selected for individual or bulk deletion.
            request: Admin request.

        Returns:
            Django's preview, counts, required permissions and protected rows.
        """
        # The collector bypasses admin querysets. PersonalFood, its Food
        # parent and Serving all use Food.__str__ for the label.
        token = redact_food_labels.set(True)
        try:
            return super().get_deleted_objects(objs, request)
        finally:
            redact_food_labels.reset(token)
