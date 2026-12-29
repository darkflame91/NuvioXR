# xr-scripts

Scripts of the NuvioXR fork that CI needs, and the sources of assets the app ships. Run them from the repo root.

**Release automation** (used by the `.github/workflows/xr-*.yml` workflows)

- `upstream_sync.py`: follows upstream releases (merge, hook check, test results, release notes); `tests/` tests it.
- `upstream_ci.sh`: the shell steps of the release workflow (build setup, signing, publishing).
- `upstream_hooks.txt`: our lines in upstream-owned files. `upstream_watch.txt`: upstream files to look at by hand.
- `upstream_known_failures.txt`: unit tests that fail in upstream too.
- `check_stored_names.py`: checks that a release build keeps the names of stored fields.

**Asset sources** (run by hand, their output is committed under `app/src/xr*`)

CI does not run them; each file's header has the commands. Licences: `xr-licenses/NOTICE-NUVIOXR.md`.

- `env_convert.py`: packs a 3D scene into the app's format (`uv`; `astcenc` or macOS). `tests/` tests it. `envpreview/` draws a scene on a Mac and holds the texture encoder (Xcode's clang).
- `rooms/`: build the two theaters (Blender 5.3 and `uv`; `grand_render.py` uses a Mac's graphics chip). `grand_build.py` and `home_build.py` read textures that are not in this repo: free ones (CC0) from Poly Haven and ambientCG, listed in the notice. The home theater's scripts expect them in `xr-local/assets/home/`.
- `audio/make_sh_hrir.py`: the head filters of spatial sound (`numpy`). Computed, no input files.
- `zipdepth_export.py`: the 2D-to-3D depth model, from ZipDepth's repo at a fixed commit (`uv`, network).
- `zipdepth_quantize.py`: its smaller int8 versions (`uv`, 20 to 50 varied film pictures of your own; other pictures give a slightly different model).
