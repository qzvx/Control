# Control sidecar

This folder is the self-contained runtime of the mod's head-aim controller.
`abcurves/` and `models/` are vendored from [ABCurves](https://github.com/optima-manent/ABCurves)
(MIT, see `LICENSE.abcurves.txt`), version 2.0.0.

`server.py` reads one JSON request per line on stdin and writes one JSON
response per line on stdout. It needs Python 3.11+ with `numpy`, `scipy` and
`numba`, plus a working ABCurves renderer library (bundled for Windows x64;
elsewhere build `runtime/c` from ABCurves and point `ABCURVES_RENDERER_LIBRARY`
at the result).
