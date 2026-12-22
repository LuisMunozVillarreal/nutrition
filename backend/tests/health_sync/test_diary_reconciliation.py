"""Read-only Android barcode reconciliation under a diary grant."""

import pytest
from django.core.cache import cache
from django.db import connection
from django.test.utils import CaptureQueriesContext

from apps.foods.models import PersonalFood
from tests.foods.test_off_reconciliation import _product
from tests.foods.test_open_food_facts import BARCODE, _off_url, _payload
from tests.health_sync.test_diary import DRAFT, _save, _send, _tokens

pytestmark = pytest.mark.django_db


@pytest.fixture
def account(client, user_factory):
    """Issue an account-bound token with isolated lookup rate limits."""
    cache.clear()
    user = user_factory()
    yield user, _tokens(client, user)["access_token"]
    cache.clear()


@pytest.mark.parametrize("staff", [False, True])
def test_diary_reuses_exact_shared_match_read_only(
    client, account, requests_mock, staff
):
    """A diary grant permits serving selection, never catalog edits."""
    # Given a shared product matching the provider except for its barcode.
    user, token = account
    user.is_staff = staff
    user.save(update_fields=["is_staff"])
    product = _product()
    requests_mock.get(_off_url(), json=_payload(brands="Ferrero"))

    # When the device scans the missing barcode.
    with CaptureQueriesContext(connection) as queries:
        food = _send(
            client, token, {"action": "lookup", "barcode": BARCODE}
        ).json()["food"]

    # Then reuse a visible serving without taking locks or writing anything.
    assert food["id"] == str(product.servings.order_by("pk").first().pk)
    assert all(row["sql"].split()[0] == "SELECT" for row in queries)
    product.refresh_from_db()
    assert product.barcode is None


def test_diary_match_requires_visible_serving(
    client, account, day_factory, requests_mock
):
    """Never substitute another account's label for an unavailable serving."""
    # Given another user's private label and a product without servings.
    owner, token = account
    day_factory(plan__user=owner)
    private = dict(DRAFT, barcode=BARCODE)
    assert _send(client, token, _save(owner, private)).status_code == 200
    product = _product()
    product.servings.all().delete()
    requests_mock.get(_off_url(), json=_payload(brands="Ferrero"))

    # When another account looks up the same barcode.
    other = day_factory().plan.user
    other_token = _tokens(client, other)["access_token"]
    lookup = {"action": "lookup", "barcode": BARCODE}
    food = _send(client, other_token, lookup).json()["food"]

    # Then only the owner can resolve the private label.
    assert food["id"] == "" and food["name"] == "Nutella"
    assert _send(client, token, lookup).json()["food"]["id"] == str(
        PersonalFood.objects.get().servings.get().pk
    )
