# xr-scripts

Scripts of the NuvioXR fork that CI needs, and the sources of assets the app ships. Run them from the repo root.

**Release automation** (used by the `.github/workflows/xr-*.yml` workflows)

- `upstream_sync.py`: follows upstream releases (merge, hook check, test results, release notes); `tests/` tests it.
- `upstream_ci.sh`: the shell steps of the release workflow (build setup, signing, publishing).
- `upstream_hooks.txt`: our lines in upstream-owned files. `upstream_watch.txt`: upstream files to look at by hand.
- `upstream_known_failures.txt`: unit tests that fail in upstream too.
- `check_stored_names.py`: checks that a release build keeps the names of stored fields.

**Asset sources** (run by hand, their output is committed under `app/src/xr*`)

- `env_convert.py`: packs a 3D scene into the app's format; `envpreview/` draws a scene on a Mac and holds the texture encoder.
- `rooms/`: the Blender scripts that build the two theaters.
- `audio/make_sh_hrir.py`: the head filters of spatial sound.
- `zipdepth_export.py`, `zipdepth_quantize.py`: the 2D-to-3D depth model.
