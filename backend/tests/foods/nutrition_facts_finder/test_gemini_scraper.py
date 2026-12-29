"""Test Gemini scraper module."""

import pytest

from apps.foods.admin.product import FoodProductForm

from . import DEFAULT_FORM_DATA


@pytest.mark.parametrize(
    "gemini_api",
    (
        [
            {
                "kcal": 100,
                "fat": 10.1,
                "saturates": 10.1,
                "carbohydrates": 10.1,
                "sugars": 10.1,
                "fibre": 10.1,
                "protein": 10.1,
                "salt": 10.1,
            }
        ]
    ),
    indirect=True,
)
def test_get_nutrition_facts_with_gemini(gemini_api):
    """Get nutrition facts with gemini."""
    # Given the following form data
    data = {
        "name": "Chicken",
        "get_info_with_gemini": True,
        **DEFAULT_FORM_DATA,
    }

    # When the form is created
    form = FoodProductForm(data=data)

    # Then the form is valid
    assert form.is_valid()

    # And gemini has been called
    gemini_api.assert_called()


@pytest.mark.parametrize(
    "lookup, gemini_api",
    [
        ({"get_info_with_gemini": True}, "I can't parse this request"),
        ({"get_info_with_gemini": True}, "unknown"),
        (
            {"scrape_info_from_url": True, "url": "https://example.com/item"},
            "I can't parse this request",
        ),
    ],
    indirect=["gemini_api"],
)
def test_invalid_gemini_response_is_a_form_error(lookup, gemini_api, mocker):
    """Show a validation error when Gemini returns non-literal text."""
    mocker.patch(
        "apps.foods.nutrition_facts_finder._follow_redirects",
        return_value=b"<html></html>",
    )
    form = FoodProductForm(
        data={**DEFAULT_FORM_DATA, "name": "Chicken", **lookup}
    )

    assert not form.is_valid()
    assert form.non_field_errors() == [
        "Could not read nutrition facts from Gemini. Please try again."
    ]
    gemini_api.assert_called_once()
