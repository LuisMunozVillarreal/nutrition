"""foods app admin config module."""

from django.contrib import admin
from django.db.models import QuerySet
from django.http.request import HttpRequest

from ..models import Food


@admin.register(Food)
class FoodAdmin(admin.ModelAdmin):
    """FoodAdmin class."""

    ordering = ("pk",)
    search_fields = [
        "brand",
        "name",
        "tags__name",
    ]

    def get_queryset(self, request: HttpRequest) -> QuerySet:
        """Restrict parent edits and autocomplete to the shared catalogue.

        Args:
            request: Admin request.

        Returns:
            Foods without a private label.
        """
        return super().get_queryset(request).filter(personalfood__isnull=True)

    def get_model_perms(self, request: HttpRequest) -> dict:
        """Get model perms.

        Return empty perms dict thus hiding the model from admin index.

        Args:
            request (object): user request.

        Returns:
            Dict: model perms
        """
        return {}
