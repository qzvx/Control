# Control sidecar

This folder is the self-contained runtime of the mod's head-aim controller.
`abcurves/` and `models/` are vendored from [ABCurves](https://github.com/optima-manent/ABCurves)
(MIT, see `LICENSE.abcurves.txt`), version 2.0.0.

`server.py` reads one JSON request per line on stdin and writes one JSON
response per line on stdout. It needs Python 3.11+ with `numpy`, plus a
working ABCurves renderer library (bundled for Windows x64; on other platforms
build `runtime/c` from the ABCurves source tree and set `ABCURVES_RENDERER_LIBRARY`
to the built library).
