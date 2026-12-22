"""Conservatively reconcile OFF drafts with the shared food catalog."""

from django.db import transaction
from django.db.models import Q

from apps.foods.models import FoodProduct
from apps.foods.open_food_facts import OpenFoodFactsProduct, equivalent_gtins

# The model historically used 0 as its default for an unknown barcode.
MISSING_BARCODES = (None, "", "0")
PRIMARY_NUTRIENTS = ("energy_kcal", "protein_g", "fat_g", "carbs_g")


def reconcile_off_product(
    draft: OpenFoodFactsProduct, *, may_update: bool
) -> FoodProduct | None:
    """Return one exact catalog match and optionally fill its absent barcode.

    Match the entire name and brand, package and nutrition basis, and all
    four primary nutrients. Do not infer equivalent units or fuzzy names.
    Ambiguous packages and established different barcodes require review.
    Only staff callers may amend this shared catalog. No products are created.

    Args:
        draft: Mapped OFF response for the scanned barcode.
        may_update: Whether the authenticated caller has catalog write access.

    Returns:
        FoodProduct | None: The existing product, or None for user review.
    """
    if not may_update:
        return _match(draft, lock=False)
    with transaction.atomic():
        product = _match(draft, lock=True)
        if product is None or product.barcode not in MISSING_BARCODES:
            return product
        # Bypass save hooks so curated nutrients, timestamps, and servings
        # remain untouched. The condition also protects non-locking backends.
        FoodProduct.objects.filter(pk=product.pk).filter(
            Q(barcode__isnull=True) | Q(barcode__in=("", "0"))
        ).update(barcode=draft.barcode)
        product.refresh_from_db()
        if product.barcode != draft.barcode:
            return None
        return product


def _match(draft: OpenFoodFactsProduct, *, lock: bool) -> FoodProduct | None:
    """Find one shared match, locking candidates only for catalog writes."""
    barcode_matches = FoodProduct.objects.filter(
        barcode__in=equivalent_gtins(draft.barcode)
    )
    # A local row may have appeared while the provider request was in flight.
    product = barcode_matches.first()
    if product is not None:
        return product
    if not draft.brand or draft.size is None or draft.size_unit is None:
        return None
    # Lock inherited nutrient rows too while updating the shared catalog.
    catalog = FoodProduct.objects.all()
    if lock:
        catalog = catalog.select_for_update()
    candidates = list(
        catalog.filter(
            name__iexact=draft.name,
            brand__iexact=draft.brand,
            size=draft.size,
            size_unit=draft.size_unit,
        ).order_by("pk")[:2]
    )
    product = barcode_matches.first()
    if product is not None:
        return product
    if len(candidates) != 1:
        return None
    product = candidates[0]
    if (
        product.barcode not in MISSING_BARCODES
        or product.nutritional_info_size != draft.nutritional_info_size
        or product.nutritional_info_unit != draft.nutritional_info_unit
        or any(
            getattr(draft, field) is None
            or getattr(product, field) != getattr(draft, field)
            for field in PRIMARY_NUTRIENTS
        )
    ):
        return None
    return product
