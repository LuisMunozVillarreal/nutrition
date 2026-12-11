# Local development

## Health-sync upload metadata

Authenticated `POST /api/health-sync/steps/` and `POST /api/health-sync/activities/`
accept two optional top-level JSON fields alongside `records`:

```json
{"records": [], "client_version": "1.2.0", "client_build": 17}
```

`client_version` must be a nonblank, printable string of at most 64 characters.
`client_build` must be a JSON integer from 1 to 2147483647. Omit either field
when unknown; explicit `null` or an invalid value returns HTTP 400.

After authentication and validation, the server stores one receipt with the
request's device, upload kind, server timestamp, and reported metadata. Omitted
fields are stored as NULL. Receipts contain no health values and are deleted
with the device. A receipt records admission only: if an import stops midway,
the receipt and any earlier committed records remain. The response format and
last-success criteria are unchanged.

## DB setup

1. Install `postgresql` server

    ```bash
    sudo apt install postgresql
    ```

2. Setup DB:

    ```bash
    sudo -u postgres psql < ../platform/kube/postgresql-init.sql
    ```

## Restore DB

    sudo -u postgres psql -d nutrition < db.dump


## Virtual environment

1. Create a local file called `.env`, with the following content:

    ```
    POSTGRESQL_USER=<postgresql-user>
    POSTGRESQL_PASSWORD=<postgresql-password>
    SECRET_KEY=<django-secret-key>
    ENVIRONMENT=development
    DEBUG=True
    ```

2. For production-like environments, also configure:

    ```
    ENVIRONMENT=production
    DEBUG=False
    SESSION_COOKIE_SECURE=True
    CSRF_COOKIE_SECURE=True
    SECURE_SSL_REDIRECT=True
    SECURE_HSTS_SECONDS=63072000
    SECURE_HSTS_INCLUDE_SUBDOMAINS=True
    SECURE_HSTS_PRELOAD=False
    CSRF_TRUSTED_ORIGINS=<comma-separated-origins>
    ```

    Use placeholders only when documenting domain values (e.g. `${BASE_DOMAIN}`,
    `https://${BASE_DOMAIN}`), never real deployment hostnames.

3. Install uv

    ```bash
    curl -LsSf https://astral.sh/uv/install.sh | sh
    ```

4. Install dependencies

    ```bash
    uv sync
    ```

5. Run local server

    ```bash
    uv run ./manage.py runserver 0:8000
    ```
