legacy-room-v20.json is copied from upstream baseline ccc6cd0:
androidApp/schemas/io.github.thatsfguy.meshcore.android.storage.MeshCoreDatabase/20.json

Keep this fixture independent of Room compiler output. The encrypted database
instrumentation test executes its exact table/index/setup SQL to verify that
upgrading Room still accepts actual pre-upgrade history and identity hashes.
