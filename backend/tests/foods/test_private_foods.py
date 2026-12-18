"""Keep personal labels out of the shared catalogue and cupboard."""

import pytest
from django.core.exceptions import ValidationError
from django.urls import reverse
from django.utils import timezone

from apps.foods.models import CupboardItem, Food, PersonalFood

pytestmark = pytest.mark.django_db


@pytest.fixture
def label(user):
    """Create a label belonging to someone other than the admin."""
    return PersonalFood.objects.create(owner=user, name="Private label")


def test_parent_food_admin_excludes_labels(
    logged_in_admin_client, food, label
):
    """The shared parent change view must not allow direct access by ID."""
    result = logged_in_admin_client.get(
        reverse("admin:foods_food_change", args=[label.pk])
    )
    assert result.status_code == 302
    result = logged_in_admin_client.get(
        reverse("admin:foods_food_change", args=[food.pk])
    )
    assert result.status_code == 200


def test_cupboard_autocomplete(
    logged_in_admin_client, food, label, admin_user
):
    """The shared picker excludes private labels even for their owners."""
    own = PersonalFood.objects.create(owner=admin_user, name="Admin label")
    response = logged_in_admin_client.get(
        reverse("admin:autocomplete"),
        {
            "app_label": "foods",
            "model_name": "cupboarditem",
            "field_name": "food",
        },
    )
    choices = {item["id"] for item in response.json()["results"]}
    assert str(food.pk) in choices
    assert choices.isdisjoint({str(label.pk), str(own.pk)})


def test_cupboard_post_rejects_label(
    logged_in_admin_client, admin_user, food, label
):
    """A forged choice fails validation without blocking shared purchases."""
    url = reverse("admin:foods_cupboarditem_add")
    data = {
        "owner": admin_user.pk,
        "food": label.pk,
        "purchased_at_0": "2025-01-01",
        "purchased_at_1": "12:00:00",
        "manual_consumed_perc": "0",
        "_save": "Save",
    }
    response = logged_in_admin_client.post(url, data)
    assert response.status_code == 200
    form = response.context["adminform"].form
    assert "food" in form.errors
    with pytest.raises(ValidationError):
        form.fields["food"].clean(label.pk)
    assert not CupboardItem.objects.exists()
    response = logged_in_admin_client.post(url, {**data, "food": food.pk})
    assert response.status_code == 302
    assert CupboardItem.objects.get().food == food


def test_cupboard_save_rejects_private_parent(label, admin_user):
    """The parent row alone cannot authorize a private cupboard item."""
    with pytest.raises(ValidationError, match="Food not found"):
        CupboardItem.objects.create(
            food=label.food_ptr, owner=admin_user, purchased_at=timezone.now()
        )
    assert not CupboardItem.objects.exists()


def test_cupboard_cannot_switch_to_label(cupboard_item, label):
    """Check the food ID even on partial saves."""
    original = cupboard_item.food_id
    cupboard_item.food_id = label.pk
    with pytest.raises(ValidationError, match="Food not found"):
        cupboard_item.save(update_fields=["food_id"])
    cupboard_item.refresh_from_db()
    assert cupboard_item.food_id == original


def test_cupboard_save_preserves_one_shot_fields(cupboard_item, admin_user):
    """Checking the food relation must not consume the fields Django saves."""
    food = Food.objects.create(name="Replacement food")
    cupboard_item.food = food
    cupboard_item.owner = admin_user
    cupboard_item.save(update_fields=iter(["food_id", "owner"]))
    cupboard_item.refresh_from_db()
    assert cupboard_item.food_id == food.pk
    assert cupboard_item.owner_id == admin_user.pk


def test_private_cupboard_row_hidden(
    logged_in_admin_client, cupboard_item, label
):
    """An existing bad link cannot leak the label."""
    CupboardItem.objects.filter(pk=cupboard_item.pk).update(food=label)
    response = logged_in_admin_client.get(
        reverse("admin:foods_cupboarditem_change", args=[cupboard_item.pk])
    )
    assert response.status_code == 302


def test_cupboard_partial_save_checks_retained_label(cupboard_item, label):
    """An omitted food cannot disguise a retained private link."""
    CupboardItem.objects.filter(pk=cupboard_item.pk).update(food=label)
    with pytest.raises(ValidationError, match="Food not found"):
        cupboard_item.save(update_fields=["owner"])
