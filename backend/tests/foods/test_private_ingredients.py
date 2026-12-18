"""Prevent private diary servings from entering the shared recipe catalogue."""

import pytest
from django.contrib.auth.models import Permission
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


def test_ingredient_serving_cannot_be_made_private(
    recipe_ingredient, private_serving
):
    """Reparenting cannot expose a private label via a public recipe."""
    serving = recipe_ingredient.food
    original = serving.food_id
    serving.food_id = private_serving.food_id
    with pytest.raises(ValidationError, match="Food not found"):
        serving.save(update_fields=["food"])
    serving.refresh_from_db()
    assert serving.food_id == original


def test_private_serving_cannot_change_visibility(private_serving, food, user):
    """Neither a public parent nor another user's label may take a serving."""
    original = private_serving.food_id
    other = PersonalFood.objects.create(owner=user, name="Other label")
    for target in (food, other):
        private_serving.food = target
        with pytest.raises(ValidationError, match="Food not found"):
            private_serving.save()
        private_serving.refresh_from_db()
        assert private_serving.food_id == original


def test_new_serving_with_explicit_key_can_be_private(user):
    """An explicit primary key only restricts an existing serving."""
    food = PersonalFood.objects.create(owner=user, name="Label")
    new = Serving.objects.create(pk=99, food=food)
    new.serving_size = 25
    new.save()
    new.refresh_from_db()
    assert new.food_id == food.pk
    assert new.serving_size == 25


def test_shared_serving_can_change_shared_food(serving, food_factory):
    """Allow normal catalogue corrections."""
    target = food_factory(name="Replacement")
    serving.food = target
    serving.save()
    serving.refresh_from_db()
    assert serving.food == target


@pytest.mark.parametrize("reverse_move", [False, True])
def test_serving_admin_rejects_cross_boundary_post(
    logged_in_admin_client, recipe_ingredient, private_serving, reverse_move
):
    """Reject a forged parent even if the editor owns the private food."""
    public = recipe_ingredient.food
    source, target = (
        (private_serving, public)
        if reverse_move
        else (public, private_serving)
    )
    original = source.food_id
    url = reverse("admin:foods_serving_change", args=[source.pk])
    response = logged_in_admin_client.get(url)
    form = response.context["adminform"].form
    data = {
        **form.initial,
        "food": target.food_id,
        "intakes-TOTAL_FORMS": 0,
        "intakes-INITIAL_FORMS": 0,
        "_save": "Save",
    }
    result = logged_in_admin_client.post(
        url, {key: value for key, value in data.items() if value is not None}
    )
    assert result.status_code == 200
    assert "food" in result.context["adminform"].form.errors
    assert form.fields["food"].clean(original).pk == original
    with pytest.raises(ValidationError):
        form.fields["food"].clean(target.food_id)
    source.refresh_from_db()
    assert source.food_id == original


def test_readonly_serving_admin(
    client, user_factory, serving, private_serving
):
    """Staff with view-only permission can still inspect a public serving."""
    viewer = user_factory(is_staff=True)
    viewer.user_permissions.add(
        Permission.objects.get(codename="view_serving")
    )
    client.force_login(viewer)
    response = client.get(
        reverse("admin:foods_serving_change", args=[serving.pk])
    )
    assert response.status_code == 200
    assert "food" not in response.context["adminform"].form.fields
    hidden = client.get(
        reverse("admin:foods_serving_change", args=[private_serving.pk])
    )
    assert hidden.status_code == 302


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
