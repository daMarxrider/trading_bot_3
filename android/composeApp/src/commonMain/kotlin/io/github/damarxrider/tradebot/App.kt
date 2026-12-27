// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.account.ImportScreen
import io.github.damarxrider.tradebot.account.ImportState
import io.github.damarxrider.tradebot.account.Journal
import io.github.damarxrider.tradebot.account.JournalPage
import io.github.damarxrider.tradebot.account.JournalState
import io.github.damarxrider.tradebot.account.OrderState
import io.github.damarxrider.tradebot.account.OrderTicket
import io.github.damarxrider.tradebot.account.PortfolioPage
import io.github.damarxrider.tradebot.account.PortfolioState
import io.github.damarxrider.tradebot.account.TradeDetail
import io.github.damarxrider.tradebot.alerts.AlertTicker
import io.github.damarxrider.tradebot.alerts.AlertsScreen
import io.github.damarxrider.tradebot.alerts.AlertsState
import io.github.damarxrider.tradebot.alerts.rememberAlertDelivery
import io.github.damarxrider.tradebot.backtest.BacktestPage
import io.github.damarxrider.tradebot.backtest.BacktestState
import io.github.damarxrider.tradebot.backtest.BasketPage
import io.github.damarxrider.tradebot.backtest.BasketState
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.calendar.CalendarPage
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.data.EconActuals
import io.github.damarxrider.tradebot.calendar.CalendarState
import io.github.damarxrider.tradebot.chart.ChartPage
import io.github.damarxrider.tradebot.chart.ChartSettings
import io.github.damarxrider.tradebot.chart.DrawingStore
import io.github.damarxrider.tradebot.chart.DrawingsState
import io.github.damarxrider.tradebot.chart.EventSources
import io.github.damarxrider.tradebot.data.CachedMarketData
import io.github.damarxrider.tradebot.data.EconCalendar
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.MarketExtras
import io.github.damarxrider.tradebot.data.createHttpClient
import io.github.damarxrider.tradebot.data.createMarketData
import io.github.damarxrider.tradebot.heatmap.HeatClient
import io.github.damarxrider.tradebot.heatmap.HeatMapPage
import io.github.damarxrider.tradebot.heatmap.HeatState
import io.github.damarxrider.tradebot.evolve.EvolvePage
import io.github.damarxrider.tradebot.evolve.EvolveState
import io.github.damarxrider.tradebot.news.NewsPage
import io.github.damarxrider.tradebot.news.NewsService
import io.github.damarxrider.tradebot.pairs.PairsPage
import io.github.damarxrider.tradebot.pairs.PairsState
import io.github.damarxrider.tradebot.scanner.ScanSetupScreen
import io.github.damarxrider.tradebot.scanner.ScannerPage
import io.github.damarxrider.tradebot.scanner.ScannerState
import io.github.damarxrider.tradebot.screener.IndexUniverses
import io.github.damarxrider.tradebot.screener.ScreenBuilderScreen
import io.github.damarxrider.tradebot.screener.ScreenerPage
import io.github.damarxrider.tradebot.screener.ScreenerState
import io.github.damarxrider.tradebot.screener.Universe
import io.github.damarxrider.tradebot.scripts.ScriptEditor
import io.github.damarxrider.tradebot.scripts.ScriptStore
import io.github.damarxrider.tradebot.scripts.ScriptsPage
import io.github.damarxrider.tradebot.scripts.ScriptsState
import io.github.damarxrider.tradebot.settings.AppSettings
import io.github.damarxrider.tradebot.settings.SettingsDeps
import io.github.damarxrider.tradebot.settings.SettingsPage
import io.github.damarxrider.tradebot.settings.SettingsScreen
import io.github.damarxrider.tradebot.shell.AppShell
import io.github.damarxrider.tradebot.shell.EXPANDED_WIDTH
import io.github.damarxrider.tradebot.shell.Page
import io.github.damarxrider.tradebot.shell.PagePlaceholder
import io.github.damarxrider.tradebot.shell.Readable
import io.github.damarxrider.tradebot.studies.ActiveStudiesScreen
import io.github.damarxrider.tradebot.studies.StudiesState
import io.github.damarxrider.tradebot.studies.StudyFormScreen
import io.github.damarxrider.tradebot.studies.StudySheet
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SymbolSearchScreen
import io.github.damarxrider.tradebot.symbols.WatchlistPanel
import io.github.damarxrider.tradebot.symbols.infoFor
import io.github.damarxrider.tradebot.symbols.quoteLookup
import io.github.damarxrider.tradebot.symbols.watchedSymbols
import io.github.damarxrider.tradebot.theme.TradebotTheme
import io.github.damarxrider.tradebot.company.CompanyClient
import io.github.damarxrider.tradebot.company.CompanyPage
import io.github.damarxrider.tradebot.company.CompanyState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll

/** Root of the shared UI; each platform's entry point (Android: MainActivity) only calls this. */
@Composable
fun App(
    /** A symbol to open on the chart at once (a tapped alert notification); [onLaunchSymbolHandled] clears it. */
    launchSymbol: String? = null,
    onLaunchSymbolHandled: () -> Unit = {},
    /** A CSV shared to the app from another one (#269); [onSharedCsvHandled] clears it. */
    sharedCsv: String? = null,
    onSharedCsvHandled: () -> Unit = {},
) {
    val http = remember { createHttpClient() }
    DisposableEffect(http) { onDispose { http.close() } }
    val store = rememberKeyValueStore()
    val secrets = rememberSecretStore()
    // first: saved studies, alerts and strategies may use the scripts' indicators
    val scripts = remember(store) { ScriptsState(ScriptStore(store).also { it.loadAll() }) }
    val settings = remember(store) { AppSettings(store).also { NewsService.repository.sources = it.newsSources } }
    // #268: one check for a newer release per start of the app (not per rotation or resume)
    val updates = remember(store) { io.github.damarxrider.tradebot.update.UpdateState(store) }
    val updateInstaller = io.github.damarxrider.tradebot.update.rememberUpdateInstaller()
    val appVersion = rememberAppVersion()
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val session = io.github.damarxrider.tradebot.update.UpdateSession
        if (!session.checked && updates.enabled && updateInstaller?.automatic == true && appVersion.isNotEmpty()) {
            session.checked = true
            updates.offer = io.github.damarxrider.tradebot.update.checkForUpdate(http, appVersion)
        }
    }
    val brokerKeys = remember(secrets, store) { BrokerKeys(secrets, store) }
    val dataKeys = remember(secrets) { io.github.damarxrider.tradebot.data.DataKeys(secrets) }
    val markets = remember(http, store) { MarketsState(createMarketData(http) { dataKeys.eodhd }, store) }
    val studies = remember(store) { StudiesState(store) }
    val chartSettings = remember(store) { ChartSettings(store) }
    val drawings = remember(store) { DrawingsState(DrawingStore(store)) }
    val eventSources = remember(http, store) {
        val wallClock = { kotlin.time.Clock.System.now().toEpochMilliseconds() }
        EventSources(
            FundamentalsClient(http, store, wallClock),
            EconCalendar(http, store, wallClock),
            MarketExtras(http, NewsService.repository, store = store),
        )
    }
    val company = remember(eventSources, markets) {
        CompanyState(CompanyClient(http, eventSources.fundamentals, { kotlin.time.Clock.System.now().toEpochMilliseconds() }) { coin -> markets.market.recent(coin, 5).lastOrNull()?.close })
    }
    val start = remember(http, store) {
        val clock = { kotlin.time.Clock.System.now().toEpochMilliseconds() }
        io.github.damarxrider.tradebot.start.StartState(io.github.damarxrider.tradebot.start.StartClient(http, store, clock), store, clock)
    }
    val screener = remember(markets) { ScreenerState(markets.market) }
    val heat = remember(http, store, eventSources) {
        val clock = { kotlin.time.Clock.System.now().toEpochMilliseconds() }
        HeatState(HeatClient(http, eventSources.fundamentals, store, clock), store, clock)
    }
    val calendar = remember(eventSources) { CalendarState(eventSources.economic) { kotlin.time.Clock.System.now().toEpochMilliseconds() } }
    LaunchedEffect(calendar, markets) {
        calendar.actuals = EconActuals(http, store, { kotlin.time.Clock.System.now().toEpochMilliseconds() })
        calendar.prefs = store
        calendar.chartSymbol = { markets.symbol.symbol }
        calendar.hourly = { markets.market.history(it, Timeframe.H1, 4400) }
    }
    val universes = IndexUniverses + markets.watchlists.lists.map { Universe("watchlist:${it.name}", it.name, it.symbols, "watchlist") }
    val scanner = remember(markets, store) { ScannerState(markets.market, store) }
    val pairs = remember(markets) { PairsState(markets.market, markets.watchlists.lists.first().symbols) }
    val evolveState = remember(markets, store) { EvolveState(markets.market, store).also { it.saved.loadAll() } }
    val backtest = remember(markets, store) { BacktestState(markets.market, store) }
    val basket = remember(markets, store, backtest) { BasketState(markets.market, store, backtest) }
    val wallNow = remember { { kotlin.time.Clock.System.now().toEpochMilliseconds() } }
    val journal = remember(store) { JournalState(Journal(store)) }
    val portfolio = remember(markets, store, brokerKeys, http) { PortfolioState(markets.market, store, brokerKeys, http, journal.journal, wallNow).also { p -> markets.held = p::heldSymbols } }
    val wallets = remember(markets, store, secrets, http) { io.github.damarxrider.tradebot.wallets.WalletsState(markets.market, store, secrets, http, wallNow) }
    val orders = remember(markets, brokerKeys, http) { OrderState(brokerKeys, http, markets.market, journal.journal, wallNow) }
    val importer = remember(markets, store, portfolio, journal) { ImportState(store, markets.market, portfolio, journal, http) }
    val syncScope = androidx.compose.runtime.rememberCoroutineScope()
    val syncDevices = remember(markets, store, secrets, portfolio, journal) {
        // a received file goes through an import of its own, not the import screen's
        val syncImporter = ImportState(store, markets.market, portfolio, journal, http)
        io.github.damarxrider.tradebot.sync.SyncDevicesState(
            io.github.damarxrider.tradebot.sync.SyncPairings(store, secrets),
            side = {
                io.github.damarxrider.tradebot.sync.PhoneSide(
                    journal.journal, store, wallNow,
                    settings = { io.github.damarxrider.tradebot.sync.PhoneSettings(store, secrets).kinds() },
                    importDocument = { broker, kind, text -> io.github.damarxrider.tradebot.account.importSynced(syncImporter, broker, kind, text) },
                )
            },
            deviceName = io.github.damarxrider.tradebot.sync.deviceName(),
            scope = syncScope,
            now = wallNow,
            exportMissing = { io.github.damarxrider.tradebot.sync.scalableExportMissing(store) },
            tradesMissing = { io.github.damarxrider.tradebot.sync.tradesFilesMissing(store) },
        )
    }
    LaunchedEffect(syncDevices.revision) {
        if (syncDevices.revision > 0) { // a sync wrote the journal, a broker file or settings (#345)
            journal.changed()
            markets.reloadWatchlists()
            settings.reloadSynced()
            NewsService.repository.sources = settings.newsSources
            portfolio.reloadSetup()
            studies.reloadLayouts()
            drawings.reload()
            wallets.store.reload()
            portfolio.load()
        }
    }
    LaunchedEffect(sharedCsv) {
        if (sharedCsv != null) {
            importer.openShared(sharedCsv)
            onSharedCsvHandled()
        }
    }
    SideEffect {
        backtest.fundamentals = eventSources.fundamentals
        portfolio.fundamentals = eventSources.fundamentals
        portfolio.wallets = wallets
        portfolio.onCsv = { text, broker -> importer.open(text, broker) }
        orders.onRecorded = { journal.changed() }
        backtest.economic = eventSources.economic
        calendar.companySource = {
            // the held stocks (with their shares) and the watched ones, whose dividend and earnings dates the Calendar lists
            val held = portfolio.summary?.holdings.orEmpty().filter { it.assetClass == io.github.damarxrider.tradebot.account.AssetClass.Stock }
                .groupBy { it.symbol }.mapValues { (_, hs) -> hs.sumOf { it.quantity } }
            val symbols = (held.keys + markets.watchlists.lists.flatMap { it.symbols })
                .filter { io.github.damarxrider.tradebot.data.FundamentalsParser.supported(it) }.distinct()
            val snaps = kotlinx.coroutines.coroutineScope {
                symbols.map { s -> async { s to eventSources.fundamentals.load(s) } }.awaitAll().toMap()
            }
            io.github.damarxrider.tradebot.calendar.CompanySymbols(snaps, held)
        }
    }
    val alerts = remember(markets, store) { AlertsState(store, markets.market) }
    LaunchedEffect(syncDevices.revision) {
        if (syncDevices.revision > 0) alerts.reload() // a sync may have written alerts (#345)
    }
    val delivery = rememberAlertDelivery()
    AlertTicker(alerts, delivery)
    var pageRequest by remember { mutableStateOf<Page?>(null) }
    LaunchedEffect(launchSymbol) {
        if (launchSymbol != null) {
            markets.chart(markets.infoFor(launchSymbol))
            alerts.open = false
            pageRequest = Page.Chart
            onLaunchSymbolHandled()
        }
    }
    // the names under the tickers (#310): the watchlists and recent symbols know some, the rest is looked up
    LaunchedEffect(markets.watchlists) {
        markets.names.learn(markets.watchlists.recent)
        markets.names.learn(markets.watchlists.lists.flatMap { it.entries })
    }
    LaunchedEffect(portfolio.ledger) { portfolio.ledgerNames().forEach { (symbol, name) -> markets.names.remember(symbol, name) } }
    TradebotTheme(settings.theme, settings.materialYou, settings.glassMotion) {
      val appScope = androidx.compose.runtime.rememberCoroutineScope()
      val loads = remember(appScope) { io.github.damarxrider.tradebot.ui.BackgroundLoads(appScope) } // outlive the pages (#331)
      androidx.compose.runtime.CompositionLocalProvider(
          io.github.damarxrider.tradebot.symbols.LocalSymbolNames provides markets.names,
          io.github.damarxrider.tradebot.ui.LocalBackground provides loads,
      ) {
        Box(Modifier.fillMaxSize()) {
            AppShell(
                onSettings = { settings.screen = SettingsPage.Main },
                onAlerts = { alerts.open = true },
                pageRequest = pageRequest,
                onPageRequestHandled = { pageRequest = null },
                firstPage = remember(settings) { settings.openingPage() },
                onPage = settings::left,
            ) { page, modifier, openPage ->
                val openCompany = { symbol: String ->
                    company.open(markets.infoFor(symbol), markets)
                    openPage(Page.Company)
                }
                val openChart = { symbol: String ->
                    markets.chart(markets.infoFor(symbol))
                    openPage(Page.Chart)
                }
                when (page) {
                    Page.Start -> Readable(modifier) {
                        io.github.damarxrider.tradebot.start.StartPage(start, portfolio, markets, eventSources, wallNow, openChart, openCompany, openPage, it, heat) { sector ->
                            heat.showWorld(sector)
                            openPage(Page.HeatMap)
                        }
                    }
                    Page.HeatMap -> HeatMapPage(heat, openChart, openCompany, onScreen = { name, symbols ->
                        screener.screenThese(Universe("heatmap", name, symbols, "from the Heat map"))
                        openPage(Page.Screener)
                    }, modifier = modifier)
                    // tablets (mockup "Tablet"): the watchlist on the left, the chart on the right
                    Page.Company -> Readable(modifier) {
                        CompanyPage(company, markets, io.github.damarxrider.tradebot.data.Day.ofMillis(wallNow()), onOpenChart = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        }, modifier = it)
                    }
                    Page.Chart -> androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
                        // a tablet shows the watchlist beside the chart; a phone on its side keeps the full width (#287)
                        if (maxWidth >= EXPANDED_WIDTH && io.github.damarxrider.tradebot.shell.LocalFullScreen.current == null) {
                            androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
                                Box(Modifier.width(300.dp).fillMaxHeight()) { WatchlistPanel(markets) }
                                androidx.compose.material3.VerticalDivider()
                                ChartPage(markets, studies, chartSettings, drawings, eventSources, Modifier.weight(1f).fillMaxHeight(), openCompany)
                            }
                        } else ChartPage(markets, studies, chartSettings, drawings, eventSources, Modifier.fillMaxSize(), openCompany)
                    }
                    Page.Screener -> ScreenerPage(
                        screener,
                        universes,
                        onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        },
                        modifier = modifier,
                    )
                    Page.Scanner -> ScannerPage(
                        scanner,
                        markets,
                        onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        },
                        modifier = modifier,
                    )
                    Page.Pairs -> PairsPage(
                        pairs,
                        markets,
                        onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        },
                        modifier = modifier,
                    )
                    Page.News -> NewsPage(
                        onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        },
                        modifier = modifier,
                        watchlist = markets.watchedSymbols,
                        quotes = remember(markets) { markets.quoteLookup() },
                    )
                    Page.Basket -> Readable(modifier) { BasketPage(basket, markets, it) }
                    Page.Calendar -> Readable(modifier) {
                        CalendarPage(calendar, it, onOpenAt = { symbol, day ->
                            markets.chartAt(markets.infoFor(symbol), day)
                            openPage(Page.Chart)
                        })
                    }
                    Page.Portfolio -> Readable(modifier) {
                        PortfolioPage(portfolio, orders, markets, onOpenSymbol = { symbol ->
                            markets.chart(markets.infoFor(symbol))
                            openPage(Page.Chart)
                        }, modifier = it, onOpenAt = { symbol, day ->
                            markets.chartAt(markets.infoFor(symbol), day)
                            openPage(Page.Chart)
                        })
                    }
                    Page.Journal -> Readable(modifier) { JournalPage(journal, it) }
                    Page.Scripts -> Readable(modifier) { ScriptsPage(scripts, it) }
                    Page.Evolve -> Readable(modifier) { EvolvePage(evolveState, markets, delivery, it) }
                    Page.Backtest -> Readable(modifier) { BacktestPage(backtest, markets, it, onShowChart = { openPage(Page.Chart) }) }
                    else -> PagePlaceholder(page, modifier)
                }
            }
            // Full screens cover the whole shell, as in the mockups (no app bar or navigation bar).
            if (alerts.open) AlertsScreen(alerts, markets, delivery)
            markets.search?.let { (target, query) -> SymbolSearchScreen(markets, target, query) }
            if (screener.builderOpen) ScreenBuilderScreen(screener, universes)
            if (scanner.setupOpen) ScanSetupScreen(scanner, markets.watchlists)
            if (studies.listOpen) ActiveStudiesScreen(studies, drawings, chartSettings)
            studies.form?.let { StudyFormScreen(studies, it) }
            if (studies.sheetOpen) StudySheet(studies)
            TradeDetail(journal)
            io.github.damarxrider.tradebot.calendar.EventScreen(calendar) { time ->
                markets.chartRelease(time, wallNow())
                pageRequest = Page.Chart
            }
            ImportScreen(importer)
            ScriptEditor(scripts)
            OrderTicket(orders, settings, markets, wallNow)
            SettingsScreen(
                settings,
                remember(brokerKeys, http, delivery, markets, updates, updateInstaller, syncDevices) {
                    SettingsDeps(
                        brokerKeys, http, delivery,
                        clearMemoryCache = { (markets.market as? CachedMarketData)?.clear() },
                        now = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
                        updates = updates,
                        installer = updateInstaller,
                        dataKeys = dataKeys,
                        sync = syncDevices,
                    )
                },
            )
            io.github.damarxrider.tradebot.update.UpdateDialogs(updates, updateInstaller, appVersion)
        }
      }
    }
}
