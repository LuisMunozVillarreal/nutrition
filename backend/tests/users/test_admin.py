"""apps.users.admin tests."""

import pytest
from django.contrib.auth.models import Permission
from django.urls import reverse

from apps.foods.models import Food, PersonalFood, Serving
from apps.users.models import User


@pytest.fixture
def private_serving(user):
    """Create a private label belonging to the account being deleted."""
    label = PersonalFood.objects.create(
        owner=user,
        brand="Secret brand",
        name="Secret name",
        serving_label="Slice",
    )
    return Serving.objects.create(food=label)


@pytest.mark.parametrize("bulk", [False, True])
def test_user_delete_redacts_private_labels(
    logged_in_admin_client, user, private_serving, bulk
):
    """Show the full cascade without exposing another user's label."""
    if bulk:
        url = reverse("admin:users_user_changelist")
        data = {"action": "delete_selected", "_selected_action": [user.pk]}
        preview = logged_in_admin_client.post(url, data)
    else:
        url = reverse("admin:users_user_delete", args=[user.pk])
        data = {}
        preview = logged_in_admin_client.get(url)

    assert preview.status_code == 200
    counts = dict(preview.context["model_count"])
    for model in (PersonalFood, Food, Serving):
        assert counts[model._meta.verbose_name_plural] == 1
    html = preview.content.decode()
    assert user.full_name in html
    assert "Secret name" not in html
    assert "Secret brand" not in html
    assert "Secret brand Secret name" in str(private_serving)

    result = logged_in_admin_client.post(url, {**data, "post": "yes"})
    assert result.status_code == 302
    assert not User.objects.filter(pk=user.pk).exists()
    assert not Food.objects.filter(pk=private_serving.food_id).exists()
    assert not Serving.objects.filter(pk=private_serving.pk).exists()


def test_user_delete_checks_related_permissions(
    client, user_factory, user, private_serving
):
    """Deleting a user still requires permission to delete their serving."""
    staff = user_factory(is_staff=True)
    staff.user_permissions.add(
        *Permission.objects.filter(codename__in=["delete_user", "delete_food"])
    )
    client.force_login(staff)
    url = reverse("admin:users_user_delete", args=[user.pk])
    preview = client.get(url)
    assert preview.status_code == 200
    assert "serving" in preview.context["perms_lacking"]
    assert client.post(url, {"post": "yes"}).status_code == 403
    assert Serving.objects.filter(pk=private_serving.pk).exists()


def test_search_renders(logged_in_admin_client, user):
    """Admin search renders."""
    # When
    result = logged_in_admin_client.get("/admin/users/user/?q=something")

    # Then
    assert result.status_code == 200


def test_add_new_renders(logged_in_admin_client):
    """Admin add renders."""
    # When
    result = logged_in_admin_client.get("/admin/users/user/add/")

    # Then
    assert result.status_code == 200


def test_edit_renders(logged_in_admin_client, user):
    """Admin edit renders."""
    # When
    result = logged_in_admin_client.get("/admin/users/user/1/change/")

    # Then
    assert result.status_code == 200
