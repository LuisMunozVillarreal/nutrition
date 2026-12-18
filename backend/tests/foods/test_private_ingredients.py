"""Prevent private diary servings from entering the shared recipe catalogue."""

import pytest
from django.contrib.auth.models import Permission
from django.core.exceptions import ValidationError
from django.db.models import ProtectedError
from django.urls import reverse

from apps.foods.models import PersonalFood, RecipeIngredient, Serving
from apps.foods.models.units import UNIT_CONTAINER, UNIT_UNIT
from apps.health_sync.diary_writes import _serving

pytestmark = pytest.mark.django_db

LABEL = {
    "name": "Private label",
    "serving": "Slice",
    "kcal": 120,
    "protein": 8,
    "carbs": 22,
    "fat": 0,
}


@pytest.fixture
def private_serving(admin_user):
    """Make a label private even to recipes edited by its owner."""
    return _serving(admin_user, LABEL)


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
    new = Serving.objects.create(pk=99, food=food, serving_size=25)
    new.refresh_from_db()
    assert new.food_id == food.pk
    assert new.serving_size == 25


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("serving_size", 2),
        ("serving_unit", UNIT_CONTAINER),
        ("fat_g", 10),
        ("salt_g", 1),
    ],
)
@pytest.mark.parametrize("partial", [False, True])
def test_reviewed_serving_is_immutable(private_serving, field, value, partial):
    """Reject changes even to zero and unset nutrients on a reviewed label."""
    original = getattr(private_serving, field)
    setattr(private_serving, field, value)
    with pytest.raises(ValidationError):
        private_serving.save(update_fields=[field] if partial else None)
    private_serving.refresh_from_db()
    assert getattr(private_serving, field) == original
    assert private_serving.energy_kcal == LABEL["kcal"]


def test_partial_save_cannot_rescale_private_nutrients(private_serving):
    """An unsaved portion change cannot feed a nutrient-only write."""
    private_serving.serving_size = 2
    with pytest.raises(ValidationError):
        private_serving.save(update_fields=["energy_kcal"])
    private_serving.refresh_from_db()
    assert private_serving.energy_kcal == LABEL["kcal"]
    assert private_serving.serving_size == 1


def test_shared_serving_can_change_shared_food(serving, food_factory):
    """Allow normal catalogue corrections."""
    target = food_factory(name="Replacement")
    serving.food = target
    serving.serving_size = 50
    serving.save()
    serving.refresh_from_db()
    assert serving.food == target
    assert serving.energy_kcal == target.energy_kcal / 2


def test_private_serving_cannot_move_within_owner(private_serving, admin_user):
    """Even an empty label cannot take the original label's only serving."""
    original = private_serving.food
    target = PersonalFood.objects.create(owner=admin_user, name="Empty label")
    private_serving.food = target
    with pytest.raises(ValidationError, match="Food not found"):
        private_serving.save(update_fields=["food"])
    assert original.servings.get() == private_serving
    assert not target.servings.exists()


@pytest.mark.parametrize("pk", [None, 99])
def test_private_serving_cannot_be_duplicated(private_serving, pk):
    """Diary replay must be able to resolve a single serving by label."""
    label = private_serving.food
    with pytest.raises(ValidationError, match="Food not found"):
        Serving.objects.create(pk=pk, food_id=label.pk)
    assert label.servings.get() == private_serving


@pytest.mark.parametrize("bulk", [False, True])
def test_standalone_private_delete_rejected(private_serving, serving, bulk):
    """Protect the saved serving even on mixed deletes or stale instances."""
    label = private_serving.food
    private_serving.food = serving.food
    with pytest.raises(ProtectedError):
        if bulk:
            Serving.objects.filter(
                pk__in=[private_serving.pk, serving.pk]
            ).delete()
        else:
            private_serving.delete()
    assert label.servings.get() == private_serving
    assert Serving.objects.filter(pk=serving.pk).exists()


def test_private_serving_owner_cascade(private_serving, admin_user):
    """Deleting the account still removes the label and its serving."""
    admin_user.delete()
    assert not PersonalFood.objects.filter(pk=private_serving.food_id).exists()
    assert not Serving.objects.filter(pk=private_serving.pk).exists()


@pytest.mark.parametrize("bulk", [False, True])
def test_serving_admin_rejects_private_delete(
    logged_in_admin_client, private_serving, serving, bulk
):
    """Reject both delete views before a protected row reaches the collector."""
    if bulk:
        url = reverse("admin:foods_serving_changelist")
        data = {
            "action": "delete_selected",
            "_selected_action": [private_serving.pk, serving.pk],
            "post": "yes",
        }
    else:
        url = reverse("admin:foods_serving_delete", args=[private_serving.pk])
        data = {"post": "yes"}
    response = logged_in_admin_client.post(url, data)
    assert response.status_code == 403
    assert private_serving.food.servings.get() == private_serving
    assert Serving.objects.filter(pk=serving.pk).exists()


def test_serving_admin_shared_delete(logged_in_admin_client, serving):
    """Shared servings can still be removed from the catalogue."""
    url = reverse("admin:foods_serving_delete", args=[serving.pk])
    response = logged_in_admin_client.post(url, {"post": "yes"})
    assert response.status_code == 302
    assert not Serving.objects.filter(pk=serving.pk).exists()


def test_admin_cannot_rescale_reviewed_label(
    logged_in_admin_client, admin_user, private_serving
):
    """Reusing a reviewed label must yield the original portion and macros."""
    url = reverse("admin:foods_serving_change", args=[private_serving.pk])
    form = logged_in_admin_client.get(url).context["adminform"].form
    data = {
        **form.initial,
        "food": private_serving.food_id,
        "serving_size": 2,
        "serving_unit": UNIT_UNIT,
        "fat_g": 10,
        "intakes-TOTAL_FORMS": 0,
        "intakes-INITIAL_FORMS": 0,
        "_save": "Save",
    }
    result = logged_in_admin_client.post(
        url, {key: value for key, value in data.items() if value is not None}
    )
    reused = _serving(admin_user, LABEL)
    assert reused.pk == private_serving.pk
    assert reused.energy_kcal == LABEL["kcal"]
    assert reused.fat_g == LABEL["fat"]
    assert (reused.serving_size, reused.serving_unit) == (1, UNIT_UNIT)
    assert result.status_code == 403
    assert not form.fields


@pytest.mark.parametrize("move", ["to_private", "to_shared", "same_owner"])
def test_serving_admin_rejects_cross_boundary_post(
    logged_in_admin_client, recipe_ingredient, private_serving, move
):
    """Reject a forged parent even if the editor owns the private food."""
    public = recipe_ingredient.food
    source = public if move == "to_private" else private_serving
    target = private_serving if move == "to_private" else public
    if move == "same_owner":
        label = PersonalFood.objects.create(
            owner=private_serving.food.owner, name="Other label"
        )
        target = Serving.objects.create(food=label)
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
    if move == "to_private":
        assert result.status_code == 200
        assert "food" in result.context["adminform"].form.errors
        assert form.fields["food"].clean(original).pk == original
        with pytest.raises(ValidationError):
            form.fields["food"].clean(target.food_id)
    else:
        assert result.status_code == 403
        assert "food" not in form.fields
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
