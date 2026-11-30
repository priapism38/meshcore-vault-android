# Repository guide

This is the public MeshCore Vault for Android fork at `priapism38/meshcore-vault-android`. The default branch retains the baseline application and maintains the homepage, fork changelog, security policy and read-only upstream monitor. Android implementation changes belong on a hardening branch.

See the [active Android development guide](https://github.com/priapism38/meshcore-vault-android/blob/hardening/android-upstream-0.11.7/CLAUDE.md) for build and test instructions. The [fork changelog](FORK_CHANGELOG.md) links tested development checkpoints. For the baseline project's conventions and historical engineering notes, see the [original guide](https://github.com/thatSFguy/meshcore-mobile-app/blob/ccc6cd0d3a48e670d66d36da4ce34130a2dcab1d/CLAUDE.md).

The weekly monitor and its offline fixtures live in `tools/upstream_monitor.py` and `tools/test_upstream_monitor.py`. Run the fixtures from the repository root with `python3 -B -m unittest discover -s tools -p test_upstream_monitor.py`. Use the [monitor workflow](.github/workflows/upstream-monitor.yml) for a live comparison.
