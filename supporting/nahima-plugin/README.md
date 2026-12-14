# DataShot plugin for Nahima (fylr)

Registers the `DATASHOT_EXPORT` event type. Without it, Nahima answers
`EventTypeNotAllowed` when DataShot sends its export statistics.
The plugin contains no code, only the manifest.

## Build

Run in this directory:

    zip -r datashot.zip datashot

## Install (Nahima admin)

1. Open the Plugin Manager and click the plus button.
2. Upload `datashot.zip`.
3. Enable the plugin.

To record which user ran an export, the base configuration's user setting
`user_in_event_group` must include the group `PLUGIN`.

ZIP upload is refused on instances configured with
`plugin.sources: marketplace`. A ZIP plugin is not updated automatically:
upload a new ZIP to replace it.

## Verify

Run an export in DataShot. The "Failed to send export statistics event"
warning should be gone, and the Event Manager should list `DATASHOT_EXPORT`.
