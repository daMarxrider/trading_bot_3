# Settings

**Settings** (bottom of the left navigation) opens a page with the categories on the left. Changes are saved to
`config.toml` right away (the interface size with its Apply button); only the lines you change are rewritten, your comments and other settings stay, a missing
file is created, and an empty field removes its line.

## Appearance

* **Theme**: **Graphite** (the default: solid warm-graphite panels, one violet accent) and **Paper** (its light twin),
  plus the older **Glass** (translucent frosted panels over a soft gradient backdrop), **Modern Dark** and **Light**,
  and your own. In every theme, up is blue-teal and down is vermilion rather than green and red, and a triangle
  always goes with the colour. Glass can blur the desktop behind the window for real: set `glass_blur = true` in
  `config.toml` and restart. It works on KWin and other X11 compositors that honour the blur-behind hint (use
  `QT_QPA_PLATFORM=xcb` on a Wayland session; KWin blurs XWayland windows), Windows 11 22H2 or newer (acrylic) and
  macOS (needs `pyobjc`). On native Wayland (including Hyprland and other wlroots compositors, where blur is a
  compositor rule) and wherever the call fails, the painted gradient stays. The UI font is IBM Plex Sans (SIL Open Font License, bundled). It applies right away
  (`theme = "graphite"` in the config).
* **Opening**: which page tradebot opens with: [Start](start.md) (the default), the chart, or the page that was open
  last (`start_page = "start"`, `"chart"` or `"last"`).
* **Interface size**: makes everything in tradebot larger or smaller than the size your desktop reports (100 %), from
  50 to 300 % (`ui_scale = "125"`). **Apply** saves it and restarts tradebot, as the size is only read at startup; it
  asks first when bots are running.
* **GPU rendering (experimental)**: draws the chart through OpenGL for smoother panning (`gpu_rendering = true`). Off
  by default, applies after a restart. Without OpenGL (no driver, a VM, a remote desktop) the chart uses the normal
  renderer and the status bar says so.

Your own theme is a JSON file in `~/.config/tradebot/themes/`. Any token you leave out falls back to the `base` theme
(`dark` or `light`):

```json
{"name": "Midnight", "base": "dark", "accent": "#ff6ad5", "bg": "#0b0b1a"}
```

Tokens: `bg`, `panel`, `panel_border`, `text`, `muted`, `accent`, `up`, `down`, `grid`, `input_bg`, `selection`,
`radius`, `glass`, `font` and `series` (the list of indicator colours).

## Integrations

* **Third-party tools**: the path to each external tool tradebot can use, such as the Scalable Capital CLI (`sc`,
  saved under `[tools]`). Leave it empty to find the tool on `PATH`. Each tool shows whether it was found, and a
  download link if it wasn't.
* **Broker API keys**: the credentials of every broker (API key, secret, passphrase, holdings CSV, ...), saved under
  `[brokers.<name>]`. They're stored in **plain text**. A key set as an environment variable
  (`TRADEBOT_<BROKER>_<KEY>`) takes precedence and is shown greyed out. Use API keys without withdrawal rights.

## Notifications

One box per channel type (Telegram bot, Discord webhook, generic webhook, email (SMTP), desktop notification) with an
**Enabled** switch, the channel's fields and the **events** to send: `trade`, `error`, `risk`, `scanner`. **Send test
message** sends to every enabled channel and shows which worked. To keep a secret out of the file, write `$ENV_NAME`
as the value and set that environment variable. Details and the by-hand format: [Brokers and live
trading](live-trading.md#notifications).

## Data & cache

Switch the disk cache on or off and set its maximum size (50 to 50,000 MB). The page shows how much chart data and
how many symbol lists are cached, and where (**Open folder**). *Clear chart data*, *Clear symbol lists* and *Clear
all* delete them after asking. See [Data providers, timeframes and the cache](data.md#the-cache).

## Sync Devices

Syncs the portfolio between the desktop and the Android app on the same network: the Journal's trades, and the
broker files set under *Integrations* (holdings, trades, Scalable's transactions). Nothing else crosses: no API keys,
passwords, wallets or settings. There is no cloud or relay; the phone talks to the computer directly.

* **The computer is found while this page is open.** Only then does it answer the phone's search (UDP port 47811)
  and run its HTTPS server (port 47812, or any free one). Leaving the page stops both.
* **Pairing.** On the phone, open *Settings → Sync Devices → Add a computer* and pick this computer from the list.
  Both screens show the same six-digit code; pair only if they match. Or click *Use a QR code instead* here and scan
  it with the phone, which needs no code. The connection is encrypted with this computer's own certificate (kept in
  the `sync` folder beside the config); the phone pins it, so another device on the network can't pose as this one.
  Paired phones are listed here, with when they last synced, and *Remove* unpairs one.
* **Syncing.** Start it with *Sync* on the phone. This computer asks first and says how many changes each side gets;
  the phone shows them in detail, lets you choose a version where a record changed on both, and asks for the
  device unlock before anything is written.
* **How it merges.** A trade is the same record on both devices (by broker and order id, or by time, symbol, side,
  amount and price), so nothing is imported twice and a second sync with nothing new does nothing. A change made on
  one side since the last sync wins; one made on both is a conflict you settle. So is a transactions or trades
  file that ends earlier than the one it would replace: the phone shows both dates and starts from the newer file. A deleted trade is deleted on the
  other side too. A broker file is exchanged whole and imported as if you had chosen it, so holdings, cost and
  dividends are rebuilt rather than copied. Files travel compressed.
* **Where received files go.** A broker file from the phone is written to the `sync` folder beside the config, and
  that broker's setting under *Integrations* points at it. Your own file is left as it was.
* **On the phone**, a Scalable export imported before Sync Devices existed wasn't kept. The phone sends one rebuilt
  from what that import left (trades, dividends, realised gains, cash), which this computer reads like a real one. A
  different export here or a later import on the phone replaces it. A phone that already has Scalable holdings keeps
  them when it receives a rebuilt file, since its average costs can differ. When the rebuilt file wouldn't read back the
  same, nothing is sent and Sync Devices on the phone asks for the export once more. The same goes for a trades file.

## Other buttons

* **Kill switch** (bottom right, in the status bar next to a chip that says the app only analyses and places no orders):
  stops every running live bot at its next check, the same as `tradebot bot kill`. While it is on, a red banner runs
  across the top. Switch it off to resume (a bot that already halted needs a restart).
* **About** (bottom of the left navigation): version, the disclaimers and the licence, the same text as [Disclaimer and licence](legal.md).
