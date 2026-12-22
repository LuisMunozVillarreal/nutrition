"""Tests for food product barcode lookup GraphQL schema."""

from decimal import Decimal

import pytest
import requests
from django.contrib.auth import get_user_model
from django.contrib.auth.models import AnonymousUser
from django.core.cache import cache

from apps.foods.models import (
    FoodProduct,
    OpenFoodFactsCacheEntry,
    OpenFoodFactsRateLimit,
    Serving,
)
from config.schema import schema

User = get_user_model()

BARCODE = "3017620422003"
OFF_PRODUCT_PAGE = "https://world.openfoodfacts.org/product/3017620422003"


@pytest.fixture(autouse=True)
def _clear_off_persistence(db):
    """Start each test with an empty OFF cache and quota window."""
    cache.clear()
    OpenFoodFactsCacheEntry.objects.all().delete()
    OpenFoodFactsRateLimit.objects.all().delete()


def _create_user(email: str, *, is_staff: bool = False):
    """Create a user.

    Args:
        email: user email.
        is_staff: whether the user may create shared food products.

    Returns:
        User: created user.
    """
    return User.objects.create_user(
        email=email,
        password="password123",
        date_of_birth="2000-01-01",
        height=170.0,
        is_staff=is_staff,
    )


def _off_url(barcode: str) -> str:
    """Return the OFF API URL for a barcode.

    Args:
        barcode: product barcode.

    Returns:
        str: OFF API product URL.
    """
    return f"https://world.openfoodfacts.org/api/v3/product/{barcode}"


def _off_payload() -> dict:
    """Return a complete OFF payload.

    Returns:
        dict: OFF API payload.
    """
    return {
        "status": "success",
        "product": {
            "product_name": "Nutella",
            "brands": "Ferrero",
            "quantity": "350 g",
            "url": None,
            "nutriments": {
                "energy-kcal_100g": 539,
                "proteins_100g": 6.3,
                "fat_100g": 30.9,
                "carbohydrates_100g": 57.5,
                "saturated-fat_100g": None,
                "sugars_100g": None,
                "fiber_100g": None,
                "salt_100g": 0.107,
            },
        },
    }


def _lookup_query(selection: str) -> str:
    """Return a foodProductByBarcode query with the given selection.

    Args:
        selection: GraphQL selection set for the lookup field.

    Returns:
        str: GraphQL query.
    """
    return (
        f'{{ foodProductByBarcode(barcode: "{BARCODE}") '
        f"{{ {selection} }} }}"
    )


def _variable_lookup_query(selection: str) -> str:
    """Return a barcode lookup query accepting a string variable.

    Args:
        selection: GraphQL selection set for the lookup field.

    Returns:
        str: GraphQL query.
    """
    return (
        "query Lookup($barcode: String!) { "
        f"foodProductByBarcode(barcode: $barcode) {{ {selection} }} }}"
    )


@pytest.mark.django_db
class TestFoodProductBarcodeLookup:
    """Tests for the food product barcode lookup query."""

    def _context(self, mocker, user):
        """Build a GraphQL context carrying the given user.

        Args:
            mocker: pytest-mock fixture.
            user: user to attach to the request.

        Returns:
            Mock: GraphQL context.
        """
        mock_context = mocker.Mock()
        mock_context.request.user = user
        return mock_context

    def test_lookup_returns_local_product_without_off_call(
        self, mocker, requests_mock
    ):
        """A local product wins and Open Food Facts is not queried."""
        user = _create_user("barcode-local@test.com")
        FoodProduct.objects.create(
            name="Local Oats",
            barcode=BARCODE,
            size=500,
            size_unit="g",
            num_servings=1,
            url="",
        )
        off = requests_mock.get(_off_url(BARCODE), json={"status": 0})

        result = schema.execute_sync(
            _lookup_query("product { id name } openFoodFacts { name }"),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        lookup = result.data["foodProductByBarcode"]
        assert lookup["product"]["name"] == "Local Oats"
        assert lookup["openFoodFacts"] is None
        assert off.call_count == 0

    def test_local_only_lookup_checks_equivalent_gtin_without_off(
        self, mocker
    ):
        """Return a local match or an empty result without touching OFF."""
        user = _create_user("lookup@example.com")
        fetch = mocker.patch("apps.foods.schema.fetch_open_food_facts_product")
        query = """query($barcode: String!) {
            foodProductByBarcode(barcode: $barcode, localOnly: true) {
                product { name } openFoodFacts { name }
            }
        }"""
        for name in (None, "Oats"):
            if name:
                FoodProduct.objects.create(
                    name=name,
                    barcode=BARCODE,
                    size=100,
                    size_unit="g",
                    num_servings=1,
                )
            result = schema.execute_sync(
                query,
                variable_values={"barcode": "0" + BARCODE},
                context_value=self._context(mocker, user),
            )
            assert result.errors is None
            assert result.data["foodProductByBarcode"] == {
                "product": {"name": name} if name else None,
                "openFoodFacts": None,
            }
        fetch.assert_not_called()

    def test_local_only_matches_non_gtin_exactly(self, mocker):
        """Keep leading zeros significant and non-GTIN lookups local."""
        user = _create_user("local-identifier@example.com")
        FoodProduct.objects.create(name="Oats", barcode="0045")
        fetch = mocker.patch("apps.foods.schema.fetch_open_food_facts_product")

        result = schema.execute_sync(
            """{
                exact: foodProductByBarcode(barcode: "0045", localOnly: true) {
                    product { barcode } openFoodFacts { name }
                }
                miss: foodProductByBarcode(barcode: "45", localOnly: true) {
                    product { barcode } openFoodFacts { name }
                }
                defaultLookup: foodProductByBarcode(barcode: "0045") {
                    product { barcode } openFoodFacts { name }
                }
            }""",
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        empty = {"product": None, "openFoodFacts": None}
        assert result.data == {
            "exact": {"product": {"barcode": "0045"}, "openFoodFacts": None},
            "miss": empty,
            "defaultLookup": empty,
        }
        fetch.assert_not_called()

    def test_lookup_returns_local_product_servings(
        self, mocker, requests_mock
    ):
        """A local product lookup can hydrate servings on demand."""
        user = _create_user("barcode-servings@test.com")
        product = FoodProduct.objects.create(
            name="Oats",
            barcode=BARCODE,
            size=500,
            size_unit="g",
            num_servings=1,
            url="",
        )
        Serving.objects.create(food=product, serving_size=50, serving_unit="g")
        off = requests_mock.get(_off_url(BARCODE), json={"status": 0})

        result = schema.execute_sync(
            _lookup_query(
                "product { id name servings { id servingSize "
                "servingUnit } } openFoodFacts { name }"
            ),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        servings = result.data["foodProductByBarcode"]["product"]["servings"]
        assert any(
            serving["servingSize"] == 50.0 and serving["servingUnit"] == "g"
            for serving in servings
        )
        assert off.call_count == 0

    def test_lookup_returns_off_draft_when_not_local(
        self, mocker, requests_mock
    ):
        """An unknown local barcode returns the OFF product draft."""
        user = _create_user("barcode-off@test.com")
        requests_mock.get(_off_url(BARCODE), json=_off_payload())

        result = schema.execute_sync(
            _lookup_query(
                "product { id } openFoodFacts { "
                "barcode brand name url size sizeUnit numServings "
                "nutritionalInfoSize nutritionalInfoUnit "
                "energyKcal proteinG fatG carbsG saturatedFatG "
                "sugarsG fibreG saltG }"
            ),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        lookup = result.data["foodProductByBarcode"]
        assert lookup["product"] is None
        draft = lookup["openFoodFacts"]
        assert draft["name"] == "Nutella"
        assert draft["brand"] == "Ferrero"
        assert draft["barcode"] == BARCODE
        assert draft["url"] == OFF_PRODUCT_PAGE
        assert draft["size"] == 350.0
        assert draft["sizeUnit"] == "g"
        assert draft["numServings"] == 1.0
        assert draft["nutritionalInfoSize"] == 100.0
        assert draft["nutritionalInfoUnit"] == "g"
        assert draft["energyKcal"] == 539.0
        assert draft["proteinG"] == 6.3
        assert draft["fatG"] == 30.9
        assert draft["carbsG"] == 57.5
        assert draft["saturatedFatG"] is None
        assert draft["sugarsG"] is None
        assert draft["fibreG"] is None
        assert draft["saltG"] == 0.11

    def test_lookup_exposes_unknown_package_fields_as_null(
        self, mocker, requests_mock
    ):
        """Drafts keep missing and multipack OFF package values nullable."""
        user = _create_user("barcode-unknown-package@test.com")
        payload = _off_payload()
        payload["product"]["quantity"] = "4 x 100 g"
        requests_mock.get(_off_url(BARCODE), json=payload)

        result = schema.execute_sync(
            _lookup_query("openFoodFacts { size sizeUnit }"),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"]["openFoodFacts"] == {
            "size": None,
            "sizeUnit": None,
        }

    def test_beverage_draft_is_compatible_with_food_product_creation(
        self, mocker, requests_mock
    ):
        """A normalized liquid package can be created with whole-pack totals."""
        user = _create_user("barcode-beverage@test.com", is_staff=True)
        payload = _off_payload()
        payload["product"].update(
            {
                "product_name": "Sparkling drink",
                "quantity": "33 cl",
                "product_quantity": 330,
                "product_quantity_unit": "ml",
                "nutriments": {
                    "energy-kcal_100g": 42,
                    "proteins_100g": 0,
                    "fat_100g": 0,
                    "carbohydrates_100g": 10.6,
                },
            }
        )
        requests_mock.get(_off_url(BARCODE), json=payload)

        lookup_result = schema.execute_sync(
            _lookup_query(
                "openFoodFacts { barcode name size sizeUnit numServings "
                "nutritionalInfoSize nutritionalInfoUnit energyKcal "
                "proteinG fatG carbsG }"
            ),
            context_value=self._context(mocker, user),
        )

        assert lookup_result.errors is None
        draft = lookup_result.data["foodProductByBarcode"]["openFoodFacts"]
        assert (draft["size"], draft["sizeUnit"]) == (330.0, "ml")
        assert (
            draft["nutritionalInfoSize"],
            draft["nutritionalInfoUnit"],
        ) == (100.0, "ml")

        create_result = schema.execute_sync(
            """
            mutation CreateFromDraft(
                $barcode: String!, $name: String!, $size: Float!,
                $sizeUnit: String!, $numServings: Float!,
                $basisSize: Float!, $basisUnit: String!,
                $energy: Float!, $protein: Float!, $fat: Float!,
                $carbs: Float!
            ) {
                createFoodProduct(
                    barcode: $barcode, name: $name, size: $size,
                    sizeUnit: $sizeUnit, numServings: $numServings,
                    nutritionalInfoSize: $basisSize,
                    nutritionalInfoUnit: $basisUnit,
                    energyKcal: $energy, proteinG: $protein,
                    fatG: $fat, carbsG: $carbs
                ) { id }
            }
            """,
            variable_values={
                "barcode": draft["barcode"],
                "name": draft["name"],
                "size": draft["size"],
                "sizeUnit": draft["sizeUnit"],
                "numServings": draft["numServings"],
                "basisSize": draft["nutritionalInfoSize"],
                "basisUnit": draft["nutritionalInfoUnit"],
                "energy": draft["energyKcal"],
                "protein": draft["proteinG"],
                "fat": draft["fatG"],
                "carbs": draft["carbsG"],
            },
            context_value=self._context(mocker, user),
        )

        assert create_result.errors is None
        created = FoodProduct.objects.get(
            pk=create_result.data["createFoodProduct"]["id"]
        )
        assert (created.size, created.size_unit) == (Decimal("330.0"), "ml")
        assert (
            created.nutritional_info_size,
            created.nutritional_info_unit,
        ) == (Decimal("100.0"), "ml")
        whole_container_energy = (
            created.energy_kcal * created.size / created.nutritional_info_size
        )
        assert whole_container_energy == Decimal("138.600")

    def test_lookup_keeps_missing_primary_nutrients_null(
        self, mocker, requests_mock
    ):
        """Missing required nutrients stay explicit for review instead of zero."""
        user = _create_user("barcode-missing-nutrients@test.com")
        payload = _off_payload()
        payload["product"]["nutriments"] = {}
        requests_mock.get(_off_url(BARCODE), json=payload)

        result = schema.execute_sync(
            _lookup_query("openFoodFacts { energyKcal proteinG fatG carbsG }"),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        draft = result.data["foodProductByBarcode"]["openFoodFacts"]
        assert draft == {
            "energyKcal": None,
            "proteinG": None,
            "fatG": None,
            "carbsG": None,
        }

    @pytest.mark.parametrize(
        "invalid_nutrient",
        ["NaN", "Infinity", "-Infinity", -0.01, 100_000_000],
    )
    def test_lookup_rejects_unusable_provider_nutrients(
        self, mocker, requests_mock, invalid_nutrient
    ):
        """OFF nutrients outside model contracts map to nullable draft values."""
        user = _create_user(
            f"invalid-nutrient-{repr(invalid_nutrient)}@test.com"
        )
        payload = _off_payload()
        payload["product"]["nutriments"] = {
            "energy-kcal_100g": invalid_nutrient,
            "proteins_100g": invalid_nutrient,
            "fat_100g": invalid_nutrient,
            "carbohydrates_100g": invalid_nutrient,
            "saturated-fat_100g": invalid_nutrient,
            "sugars_100g": invalid_nutrient,
            "fiber_100g": invalid_nutrient,
            "salt_100g": invalid_nutrient,
        }
        requests_mock.get(_off_url(BARCODE), json=payload)

        result = schema.execute_sync(
            _lookup_query(
                "openFoodFacts { energyKcal proteinG fatG carbsG "
                "saturatedFatG sugarsG fibreG saltG }"
            ),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"]["openFoodFacts"] == {
            "energyKcal": None,
            "proteinG": None,
            "fatG": None,
            "carbsG": None,
            "saturatedFatG": None,
            "sugarsG": None,
            "fibreG": None,
            "saltG": None,
        }

    def test_lookup_unknown_barcode_returns_empty(self, mocker, requests_mock):
        """A barcode unknown to both sources returns an empty lookup."""
        user = _create_user("barcode-miss@test.com")
        requests_mock.get(_off_url(BARCODE), json={"status": 0})

        result = schema.execute_sync(
            _lookup_query("product { id } openFoodFacts { name }"),
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"] == {
            "product": None,
            "openFoodFacts": None,
        }

    def test_lookup_empty_barcode_skips_off(self, mocker, requests_mock):
        """A blank barcode returns an empty lookup without querying OFF."""
        user = _create_user("barcode-blank@test.com")
        off = requests_mock.get(
            _off_url(BARCODE), json={"status": "success", "product": {}}
        )

        result = schema.execute_sync(
            '{ foodProductByBarcode(barcode: "") '
            "{ product { id } openFoodFacts { name } } }",
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"] == {
            "product": None,
            "openFoodFacts": None,
        }
        assert off.call_count == 0

    def test_lookup_rejects_invalid_gtin_before_local_or_off(
        self, mocker, requests_mock
    ):
        """A QR URL cannot match a local barcode or reach OFF."""
        user = _create_user("barcode-invalid@test.com")
        qr_url = "https://example.com/qr/3017620422003"
        FoodProduct.objects.create(name="Invalid local", barcode=qr_url)

        result = schema.execute_sync(
            _variable_lookup_query(
                "product { id name } openFoodFacts { name }"
            ),
            variable_values={"barcode": qr_url},
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"] == {
            "product": None,
            "openFoodFacts": None,
        }
        assert not requests_mock.called

    def test_lookup_normalizes_whitespace_before_local_lookup(
        self, mocker, requests_mock
    ):
        """A valid GTIN with surrounding whitespace retains local precedence."""
        user = _create_user("barcode-normalized@test.com")
        FoodProduct.objects.create(name="Local normalized", barcode=BARCODE)

        result = schema.execute_sync(
            _variable_lookup_query(
                "product { id name } openFoodFacts { name }"
            ),
            variable_values={"barcode": f" \t{BARCODE}\n"},
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        lookup = result.data["foodProductByBarcode"]
        assert lookup["product"]["name"] == "Local normalized"
        assert lookup["openFoodFacts"] is None
        assert not requests_mock.called

    @pytest.mark.parametrize(
        ("stored_barcode", "scanned_barcode"),
        [
            ("036000291452", "0036000291452"),
            ("0036000291452", "036000291452"),
            ("00036000291452", "0036000291452"),
            ("3017620422003", "03017620422003"),
            ("03017620422003", "3017620422003"),
        ],
    )
    def test_lookup_matches_legacy_equivalent_gtin_forms(
        self, mocker, requests_mock, stored_barcode, scanned_barcode
    ):
        """Canonical scans match equivalent legacy UPC/EAN/GTIN-14 storage."""
        user = _create_user(
            f"legacy-{stored_barcode}-{scanned_barcode}@test.com"
        )
        FoodProduct.objects.create(
            name="Legacy representation", barcode=stored_barcode
        )

        result = schema.execute_sync(
            _variable_lookup_query(
                "product { id name } openFoodFacts { name }"
            ),
            variable_values={"barcode": scanned_barcode},
            context_value=self._context(mocker, user),
        )

        assert result.errors is None
        lookup = result.data["foodProductByBarcode"]
        assert lookup["product"]["name"] == "Legacy representation"
        assert lookup["openFoodFacts"] is None
        assert not requests_mock.called

    def test_lookup_requires_authentication(self, mocker, requests_mock):
        """Anonymous users get an empty lookup without querying OFF."""
        off = requests_mock.get(
            _off_url(BARCODE), json={"status": "success", "product": {}}
        )
        mock_context = mocker.Mock()
        mock_context.request.user = AnonymousUser()

        result = schema.execute_sync(
            _lookup_query("product { id } openFoodFacts { name }"),
            context_value=mock_context,
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"] == {
            "product": None,
            "openFoodFacts": None,
        }
        assert off.call_count == 0

    def test_lookup_without_request_user_returns_empty(
        self, mocker, requests_mock
    ):
        """A context without a request user gets an empty lookup."""
        off = requests_mock.get(
            _off_url(BARCODE), json={"status": "success", "product": {}}
        )
        mock_context = mocker.Mock()
        mock_context.request.user = None

        result = schema.execute_sync(
            _lookup_query("product { id } openFoodFacts { name }"),
            context_value=mock_context,
        )

        assert result.errors is None
        assert result.data["foodProductByBarcode"] == {
            "product": None,
            "openFoodFacts": None,
        }
        assert off.call_count == 0

    def test_lookup_off_failure_raises_graphql_error(
        self, mocker, requests_mock
    ):
        """OFF connectivity failures surface as GraphQL errors."""
        user = _create_user("barcode-error@test.com")
        requests_mock.get(
            _off_url(BARCODE),
            exc=requests.exceptions.ConnectionError,
        )

        result = schema.execute_sync(
            _lookup_query("product { id }"),
            context_value=self._context(mocker, user),
        )

        assert result.errors is not None
        assert "Open Food Facts lookup failed" in str(result.errors[0])
