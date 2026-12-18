"""Prevent private diary servings from entering the shared recipe catalogue."""

import pytest
from django.core.exceptions import ValidationError
from django.urls import reverse

from apps.foods.models import PersonalFood, RecipeIngredient, Serving

pytestmark = pytest.mark.django_db


@pytest.fixture
def private_serving(admin_user):
    """Make a label private even to recipes edited by its owner."""
    food = PersonalFood.objects.create(
        owner=admin_user, name="Private label", serving_label="Slice"
    )
    return Serving.objects.create(food=food)


def test_private_ingredient_create_rejected(recipe, private_serving, food):
    """A direct save must check the persisted serving, not cached food."""
    private_serving.food = food
    with pytest.raises(ValidationError, match="Serving not found"):
        RecipeIngredient.objects.create(recipe=recipe, food=private_serving)
    assert not recipe.ingredients.exists()


def test_private_ingredient_update_rejected(
    recipe_ingredient, private_serving
):
    """A partial update cannot replace a public ingredient with a private one."""
    original = recipe_ingredient.food
    recipe_ingredient.food_id = private_serving.pk
    with pytest.raises(ValidationError, match="Serving not found"):
        recipe_ingredient.save(update_fields=["food"])
    recipe_ingredient.refresh_from_db()
    assert recipe_ingredient.food == original


def test_recipe_autocomplete_excludes_private_servings(
    logged_in_admin_client, private_serving, serving
):
    """Only public serving choices appear in the admin autocomplete response."""
    response = logged_in_admin_client.get(
        reverse("admin:autocomplete"),
        {
            "app_label": "foods",
            "model_name": "recipeingredient",
            "field_name": "food",
        },
    )
    assert response.status_code == 200
    choices = {item["id"] for item in response.json()["results"]}
    assert str(serving.pk) in choices
    assert str(private_serving.pk) not in choices


def test_recipe_inline_rejects_forged_private_choice(
    logged_in_admin_client, private_serving, recipe, serving
):
    """The actual inline form rejects a forged ID but accepts a shared one."""
    response = logged_in_admin_client.get(
        reverse("admin:foods_recipe_change", args=[recipe.pk])
    )
    inline = response.context["inline_admin_formsets"][0].formset
    field = inline.empty_form.fields["food"]
    assert field.clean(serving.pk) == serving
    with pytest.raises(ValidationError):
        field.clean(private_serving.pk)
