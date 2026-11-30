# tradebot

## GUI work (`src/tradebot/gui/`, `android/`)

- Before changing anything the user sees in the desktop app (layout, colours, fonts, QSS in `theme.py`, dialogs, icons, copy) or the Android app, invoke the `impeccable` skill. The design detector hook scans `.py` files (regex rules, so QSS in `theme.py` and inline stylesheets) because `.impeccable/config.json` declares `{"ext": ".py", "engine": "text"}` under `detector.extensions`; that folder is gitignored, so on a new checkout run `impeccable hooks on` and add the extension again. It only reports findings; a clean edit stays silent.
- `PRODUCT.md` holds the product context (platform `adaptive`: the PyQt6 desktop app and the Compose Android app). The mockups are in `mockups/`, which is local and not published (#198): the desktop Graphite redesign (`mockups/index.html`, #191), the Android port (`mockups/android/`), Dividends (`mockups/dividends/`), the symbol dialog. On a new checkout, restore the desktop ones from history: `git ls-tree -r --name-only 8bc1c68^ mockups/ | xargs -I{} sh -c 'mkdir -p "$(dirname {})"; git show "8bc1c68^:{}" > "{}"'`. Match the mockup for the screen you touch, in both Graphite and Paper.
- Up/down figures always pair colour with a drawn triangle. Text must fit at 1440x900 and at the minimum window size (1024x640).

## Design reviews in Impeccable Live

The apps aren't web pages, so Live works on HTML: the mockups and a gallery of the real app.

1. Capture the gallery (`mockups/gallery/`, local: the shots show the user's own watchlists):
   `PYTHONPATH=$PWD/src .venv/bin/python scripts/design_gallery.py` renders every desktop page in Graphite and Paper at 1440x900 and 1024x640 offscreen (on a copy of the settings), plus the Alerts and About dialogs; add `--android emulator-5554` for every Android screen (emulator only, never the phone). `--no-desktop` with or without `--android` keeps the other platform's earlier shots.
2. `.impeccable/live/config.json` (local) is `{"files":["mockups/**/*.html"],"insertBefore":"</body>","commentSyntax":"html","cspChecked":true}`.
3. `/impeccable live` on `mockups/gallery/index.html` (the hub: it links every mockup). Clicking a screenshot and asking for a change arrives as a steer: make the change in the Qt or Compose code, then recapture. Variants (`generate`) only make sense on the HTML mockups.
