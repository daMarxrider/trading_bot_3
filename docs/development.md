# Development

## Layout

```
src/tradebot/
  core/        ops (NumPy/torch time-series primitives), OHLC container, registry + plugin loader, models, timeframes
  indicators/  BaseIndicator and the built-in indicators
  algorithms/  BaseAlgorithm, built-in strategies, the combo builder, the pool
  analysis/    loop-based pattern detection (Elliott waves), halving schedule, pairs statistics, Monte Carlo
  data/        providers (ccxt exchanges, yfinance, Alpha Vantage, FMP), MarketDataEngine, disk cache, currencies
  brokers/     BaseBroker; ccxt brokers (Binance, KuCoin, Pionex); semi-automated Scalable / Trade Republic; paper
  backtest/    vectorized engine, metrics, baselines, slippage, report export, pairs backtest
  optimize/    backend selection (CUDA, ROCm, CPU), genetic algorithm, particle swarm, comparison, walk-forward, meta-search
  evolve/      genetic programming of whole strategies: typed primitives, trees, search, plugin export
  live/        TradingBot, pairs bot, risk guards
  portfolio.py, screener.py, screen_filters.py, scanner.py, scripts.py, news.py, notify.py, config.py, glossary.py, legal.py
  cli/         typer + rich + plotext
  gui/         PyQt6 + pyqtgraph
examples/plugins/   example plugins          docs/   this documentation
tests/              pytest suite             scripts/   benchmarks and the docs check
packaging/          PyInstaller spec for the binaries
```

## Tests

```sh
uv sync --extra gui
uv run pytest
uv run pytest --slow                   # also the minutes-long tests (CI runs them on PRs labelled `slow tests`)
QT_QPA_PLATFORM=offscreen uv run pytest tests/test_gui.py    # GUI tests without a display
uv run python scripts/bench_chart.py   # chart redraw and pan times for 500 / 5,000 / 50,000 candles
uv run python scripts/bench_gui.py     # how long the window takes to react while a background thread computes
uv run python scripts/bench_chart.py --onscreen   # the same on the real display; --opengl with GPU rendering
```

The tests cover indicator accuracy against pandas reference implementations, backtest math on hand-checked series,
NumPy/torch-CPU/CUDA parity of batched fitness, the broker abstractions, data-engine fallback, plugin loading (including
the worked example), the live bot and its risk guards, portfolio and dividend metrics, the screener, news parsing, and
offscreen rendering of every GUI theme. Torch-only tests skip themselves without torch. Tests never touch your config,
cache or the network: they use private temporary folders.

## App-launcher entry for a checkout

`scripts/install-dev-launcher.sh` (Linux, macOS) or `scripts\install-dev-launcher.ps1` (Windows) adds a separate
"Tradebot (dev)" entry that starts this checkout's `tradebot gui` from `uv run`'s virtualenv; `--uninstall`
(`-Uninstall` in PowerShell) removes it. It is `uv run tradebot desktop install --dev`:

* Linux: `tradebot-dev.desktop` and icons under `~/.local/share` (or `$XDG_DATA_HOME`). The entry sets
  `TRADEBOT_DESKTOP_ID=tradebot-dev`, so on Wayland it gets its own icon and name next to the release entry; on X11 the
  window class is still `tradebot`, so both entries can group together in the taskbar.
* Windows: a `Tradebot (dev).lnk` Start Menu shortcut running the virtualenv's `pythonw.exe` (no console window).
* macOS: a small `Tradebot (dev).app` in `~/Applications` whose launcher script runs the virtualenv's `tradebot gui`.

Run it again if you move the checkout or recreate `.venv`. The tests use `--prefix`-style temporary folders and fake the
platform, so they never touch your real menu. The icons come from one source image: put it at
`packaging/linux/icon-source.png` and run `QT_QPA_PLATFORM=offscreen uv run --extra gui python packaging/linux/make_icons.py`
(PNGs, SVG, `.ico`, `.icns`; no Pillow or `iconutil` needed).

## Continuous integration

* `tests.yml`: runs on every pull request: `pytest` (Linux, Python 3.14, offscreen Qt) and `pytest-os`, the same suite
  on Windows and macOS. All three (`pytest`, `pytest (windows-latest)`, `pytest (macos-latest)`) are **required
  checks** for merging. CI runs pytest in parallel (`pytest-xdist`, `-n auto --dist loadfile`: each test module stays in
  one worker); run it single-process locally. There is no second run on the push to `main`: a branch must be up to date
  before it merges, so the PR's run already tested the tree that lands.
* `slow-tests.yml`: runs the tests marked `slow` on PRs labelled `slow tests`, on all three systems. It's separate from
  `tests.yml`, so a label never restarts the required checks.
* `docs.yml`: checks the documentation, see below.
* `tag.yml`: tags every merge into `main` with the next version.
* `release.yml`: once the tests have passed, builds the standalone binaries with PyInstaller (`packaging/tradebot.spec`, the
  steps are in `build.yml`) and
  publishes them on the GitHub Release of a `v*` tag. For a tag it first looks for the green `tests` run of the merged PR
  whose head has the tagged commit's tree and only runs `tests.yml` itself when there is none (a manual run from a
  branch, a tag pushed by hand). The Linux tarball also holds `install.sh` and the Windows zip `install.ps1`; the smoke tests
  install and remove the launcher entry on each OS (Linux: also `desktop-file-validate` and `appstreamcli`; macOS: the
  copied bundle must still pass `codesign --verify`). They also start the GUI: on Windows that must add the Start menu
  entry, on Linux it must not write one. macOS gets a `.dmg` (the app and a link to `/Applications`) besides the `.zip`; it is
  mounted and its app's signature checked before it is published. No release waits for the Apple Silicon build, because GitHub
  often has no machine for it: its files are added when it is done. A job that got no machine within 15 minutes is started
  again up to three times (`rerun.yml`), unless a newer version is out.
  On a tag it first stamps `__version__` in `src/tradebot/__init__.py` with the tag's version (the file in the repo is
  not bumped), and the spec puts that version into the Windows exes' version resource (product name `tradebot`) and the
  macOS `Info.plist`; the smoke tests check both.

## Branches, pull requests and releases

* Never commit to `main`. Work on a branch (`feature/<issue>-<slug>`, `docs/<issue>-<slug>`), open a pull request that
  says `Closes #<issue>`, and merge it after the checks pass.
* Versions follow [semantic versioning](https://semver.org). **Every merge into `main` is tagged automatically**, and the
  merged PR's label picks the bump:

| Label on the PR | Meaning | Example |
|---|---|---|
| `release: major` | a breaking change | v1.4.2 to v2.0.0 |
| `release: minor` | a new feature | v1.4.2 to v1.5.0 |
| none | a bugfix, a documentation change or purely cosmetic | v1.4.2 to v1.4.3 |

* Don't add third-party tools or broker assets to the repo or the binaries ([Extending](extending.md#rules-for-contributions)).

## Documentation

The pages in `docs/` are plain Markdown that a new user can read in order; start at [the index](index.md). The README is a
short front page that links here. Rules of thumb: short pages, task-oriented, copy-paste examples, and every claim checked
against the code.

```sh
python scripts/check_docs.py           # what CI runs
python scripts/check_docs.py --write   # regenerate docs/cli-reference.md after changing a command or option
```

The check fails when

* a relative link or `#anchor` in the README or `docs/` points nowhere,
* `docs/cli-reference.md` differs from what the Typer commands generate (so a new command or option can't go undocumented),
* `docs/cli.md` doesn't mention a command, or
* `docs/legal.md` no longer contains the exact disclaimer text of `src/tradebot/legal.py` (which the About dialog, the
  `--version` output and the live-trading notice use).

When you add a GUI page or a feature, update its page in the same pull request. Screenshots are optional; if you add any,
make them with the offscreen render (`QT_QPA_PLATFORM=offscreen`) so they can be regenerated.
