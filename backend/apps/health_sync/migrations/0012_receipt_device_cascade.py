"""Catch receipts committed after Django collected a device's children."""

from django.db import migrations

# Keep the name from 0011 and Django's deferred FK checks in both directions.
REPLACE_DEVICE_FK = """
    ALTER TABLE health_sync_healthsyncuploadreceipt
      DROP CONSTRAINT health_sync_healthsy_device_id_b60ae873_fk_health_sy,
      ADD CONSTRAINT health_sync_healthsy_device_id_b60ae873_fk_health_sy
        FOREIGN KEY (device_id) REFERENCES health_sync_healthsyncdevice (id)
"""


def cascade_on_device_delete(apps, schema_editor):
    if schema_editor.connection.vendor == "postgresql":
        schema_editor.execute(
            REPLACE_DEVICE_FK
            + " ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED"
        )


def restore_device_fk(apps, schema_editor):
    if schema_editor.connection.vendor == "postgresql":
        schema_editor.execute(
            REPLACE_DEVICE_FK + " DEFERRABLE INITIALLY DEFERRED"
        )


class Migration(migrations.Migration):
    dependencies = [("health_sync", "0011_upload_receipt")]
    operations = [
        migrations.RunPython(cascade_on_device_delete, restore_device_fk)
    ]
