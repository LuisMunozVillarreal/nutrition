"""Exercise diary rollback on populated and empty tables."""

from uuid import uuid4

import pytest
from django.db import connection
from django.db.migrations.exceptions import IrreversibleError
from django.db.migrations.executor import MigrationExecutor

from apps.foods.models import Food, PersonalFood, Serving
from apps.health_sync.models import DiaryMutation

pytestmark = pytest.mark.django_db(transaction=True)
FOODS_BEFORE = ("foods", "0039_open_food_facts_cache_and_rate_limit")
SYNC_BEFORE = ("health_sync", "0013_diary_consent")


@pytest.fixture(autouse=True)
def restore_migrations():
    """Restore the latest schema even after an unexpected rollback."""
    yield
    executor = MigrationExecutor(connection)
    executor.migrate(executor.loader.graph.leaf_nodes())


def test_rollback_preserves_private_ownership(user):
    """Refuse to leave a public parent food and serving behind."""
    food = PersonalFood.objects.create(
        owner=user, name="Private label", serving_label="Slice"
    )
    serving = Serving.objects.create(food=food)
    with pytest.raises(IrreversibleError, match="PersonalFood"):
        MigrationExecutor(connection).migrate([FOODS_BEFORE])
    assert PersonalFood.objects.get(pk=food.pk).owner == user
    assert Serving.objects.get(pk=serving.pk).food.pk == food.pk


def test_rollback_preserves_diary_receipts(user):
    """Refuse to forget the request ID of a committed mutation."""
    receipt = DiaryMutation.objects.create(
        user=user,
        request_id=uuid4(),
        digest="a" * 64,
        object_id=1,
        revision="r",
    )
    with pytest.raises(IrreversibleError, match="DiaryMutation"):
        MigrationExecutor(connection).migrate([SYNC_BEFORE])
    saved = DiaryMutation.objects.get(user=user, request_id=receipt.request_id)
    assert saved == receipt


def test_empty_tables_can_be_reversed_and_reapplied():
    """Allow a downgrade before the first private label or diary write."""
    food = Food.objects.create(name="Shared")
    MigrationExecutor(connection).migrate([FOODS_BEFORE, SYNC_BEFORE])
    tables = connection.introspection.table_names()
    assert PersonalFood._meta.db_table not in tables
    assert DiaryMutation._meta.db_table not in tables
    executor = MigrationExecutor(connection)
    executor.migrate(executor.loader.graph.leaf_nodes())
    assert not PersonalFood.objects.exists()
    assert not DiaryMutation.objects.exists()
    assert Food.objects.get(pk=food.pk).name == "Shared"
