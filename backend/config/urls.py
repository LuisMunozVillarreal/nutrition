"""nutrition URL Configuration."""

import django_sql_dashboard
from django.conf import settings
from django.contrib import admin
from django.http import HttpRequest, HttpResponse
from django.urls import include, path
from django.views.decorators.csrf import csrf_exempt
from django.views.generic.base import RedirectView
from strawberry.django.views import GraphQLView

from apps.health_sync.auth import (
    authorize_device,
    exchange_token,
    revoke_device,
)
from apps.health_sync.diary import diary
from apps.health_sync.views import pair_device, upload_activities, upload_steps
from config.schema import schema


def healthcheck(_request: HttpRequest) -> HttpResponse:
    """Return a lightweight liveness payload for container probes.

    Returns:
        HttpResponse: 200 response with body ``"ok"``.
    """
    return HttpResponse("ok", status=200)


urlpatterns = [
    path("_nested_admin/", include("nested_admin.urls")),
    path("admin/", admin.site.urls),
    path("dashboard/", include(django_sql_dashboard.urls)),
    path(
        "favicon.ico",
        RedirectView.as_view(url=settings.STATIC_URL + "favicon.ico"),
    ),
    path("graphql/", csrf_exempt(GraphQLView.as_view(schema=schema))),
    path("healthz/", healthcheck),
    path("api/health-sync/authorize/", authorize_device),
    path("api/health-sync/token/", exchange_token),
    path("api/health-sync/revoke/", revoke_device),
    path("api/health-sync/diary/", diary, name="health-sync-diary"),
    path("api/health-sync/pair/", pair_device, name="health-sync-pair"),
    path("api/health-sync/steps/", upload_steps, name="health-sync-steps"),
    path(
        "api/health-sync/activities/",
        upload_activities,
        name="health-sync-activities",
    ),
]
