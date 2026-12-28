package io.github.b077as.parsel;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.github.b077as.parsel.account.AccountService;
import io.github.b077as.parsel.account.AutoConfig;
import io.github.b077as.parsel.account.UserFacingException;
import io.github.b077as.parsel.attach.AttachmentService;
import io.github.b077as.parsel.credentials.CredentialBroker;
import io.github.b077as.parsel.mail.FakeMailService;
import io.github.b077as.parsel.mail.LocalMailService;
import io.github.b077as.parsel.mail.MailService;
import io.github.b077as.parsel.imap.ImapClient;
import io.github.b077as.parsel.send.SendService;
import io.github.b077as.parsel.install.AppsFeatures;
import io.github.b077as.parsel.install.OnScreen;
import io.github.b077as.parsel.settings.SettingsStore;
import io.github.b077as.parsel.settings.SettingsStore.Settings;
import io.github.b077as.parsel.settings.ThemeRequest;
import io.github.b077as.parsel.store.Database;
import io.github.b077as.parsel.store.MailStore;
import io.github.b077as.parsel.sync.SyncService;
import io.github.b077as.jolt.AppOptions;
import io.github.b077as.jolt.AppResources;
import io.github.b077as.jolt.Application;
import io.github.b077as.jolt.CloseDecision;
import io.github.b077as.jolt.ColorScheme;
import io.github.b077as.jolt.CrashEvent;
import io.github.b077as.jolt.FileDialogOptions;
import io.github.b077as.jolt.LoadFailure;
import io.github.b077as.jolt.OpenWindowRequest;
import io.github.b077as.jolt.ResourceOptions;
import io.github.b077as.jolt.Rpc;
import io.github.b077as.jolt.RpcException;
import io.github.b077as.jolt.SecurityPolicy;
import io.github.b077as.jolt.SessionEndReason;
import io.github.b077as.jolt.WebWindow;
import io.github.b077as.jolt.WindowOptions;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parsel: a desktop webmail client. Java owns mail, storage and logic; the Vue page in {@code frontend/} is the UI.
 *
 * <p>Normally the page is the build output in {@code src/main/resources/ui}, served from inside the web view. With
 * {@code -Dparsel.dev=true} it loads the Vite dev server instead ({@code npm run dev} in {@code frontend/}) for hot reload.
 * {@code -Dparsel.vault=true} keeps passwords in the encrypted vault even where an OS keystore exists. {@code -Dparsel.data=<folder>} uses that folder instead of the real profile. With {@code -Dparsel.demo=true} it shows invented mail and touches no account, database or keystore. With
 * {@code -Dparsel.smoke=true} (which implies demo) it checks that the page rendered, prints the result and exits.
 *
 * <p>A window asks its page before it closes ({@link WebWindow#askPageToClose}; the page's half is {@code closing.ts}),
 * reloads a page whose process crashed, and the main window is made again when the whole web view is lost. The sync is
 * stopped when the system ends the session.
 */
public final class App {

    private static final System.Logger LOG = System.getLogger(App.class.getName());
    private static final String APP_ID = "com.parsel.app";
    /** The name of the init script that carries the saved settings into a page (see {@link #bootScript}). */
    private static final String BOOT_SCRIPT = "parsel.boot";
    private static final String DEV_SERVER = "http://127.0.0.1:5173";
    /** The normal size of the window (what Restore gives after maximizing), and the smallest it can be resized to. */
    private static final int WINDOW_WIDTH = 1280;
    private static final int WINDOW_HEIGHT = 720;
    /** The envelope of the window, taskbar and tray icon, as 0xRRGGBB: white in every theme. */
    private static final int ICON_ENVELOPE = 0xFFFFFF;
    /** How many times the main window is made again after the whole web view was lost, before giving up. */
    private static final int MAX_NEW_WINDOWS = 3;
    /** The system may end the process soon after announcing the end of a session. */
    private static final Duration SESSION_END_WAIT = Duration.ofSeconds(4);
    private static final Duration SMOKE_WAIT = Duration.ofSeconds(20);
    private static final Gson GSON = new Gson();

    /** The only addresses a pop-out window may be opened on: `/?popout=<message id>&folder=<folder id>` or `/?compose=<token>`. */
    private static final Pattern POPOUT_PATH = Pattern.compile(
            "/\\?(popout=[A-Za-z0-9_-]{1,40}&folder=[A-Za-z0-9_-]{1,40}|compose=" + DraftStash.TOKEN.pattern() + ")");
    private static final Pattern COMPOSE_PATH = Pattern.compile("compose=(" + DraftStash.TOKEN.pattern() + ")");
    private static final int POPOUT_MIN_WIDTH = 560;
    private static final int POPOUT_MIN_HEIGHT = 420;

    private final Application app;
    private final SettingsStore settings;
    private final Path dataDir;
    private final boolean dev;
    private final boolean smoke;
    private final boolean demo;

    private final DraftStash drafts = new DraftStash();
    /** Every open window: each gets the new boot script when the settings change. */
    private final Set<WebWindow> windows = ConcurrentHashMap.newKeySet();
    /** Windows holding a message that was written and not sent. */
    private final Set<WebWindow> unsent = ConcurrentHashMap.newKeySet();
    /** Windows a message being written was moved to, with its token. */
    private final Map<WebWindow, String> composeWindows = new ConcurrentHashMap<>();

    private volatile WebWindow main;
    private volatile Rpc mainRpc;
    private boolean quitAsked; // UI thread only
    private AtomicBoolean mainShown; // UI thread only
    private int newWindows; // UI thread only
    private boolean trayAvailable;
    /** The mail screen comes up directly: there is an account and no vault to unlock first, so the skeleton matches. */
    private boolean opensOnMail;
    private TrayController tray;
    private SyncService sync;
    /** What a window's page can ask of the mail layer. */
    private BiConsumer<Rpc, WebWindow> mailWiring;
    private CompletableFuture<Void> closingSync;

    private App(Application app, SettingsStore settings, Path dataDir, boolean dev, boolean smoke, boolean demo) {
        this.app = app;
        this.settings = settings;
        this.dataDir = dataDir;
        this.dev = dev;
        this.smoke = smoke;
        this.demo = demo;
    }

    public static void main(String[] args) {
        boolean dev = Boolean.getBoolean("parsel.dev");
        boolean smoke = Boolean.getBoolean("parsel.smoke");
        boolean demo = Boolean.getBoolean("parsel.demo") || smoke;

        // Before any window: lets the taskbar show the window's accent icon instead of the installer shortcut's (see WindowsTaskbar).
        WindowsTaskbar.setAppId(APP_ID);
        // After a self-update the installer's "Apps & features" entry still names the first version: correct it (installed copies only).
        Thread.ofVirtual().start(AppsFeatures::syncVersion);

        // GTK's file chooser prints harmless "GFileInfo created without standard::size" warnings on Linux; hide just those.
        // Refusing injected code keeps DLLs other programs inject (audio effects, overlays) out of the process (Windows; no-op elsewhere).
        // Every process sharing the web view data folder must use the same setting: only this one does (the launcher has its own).
        AppOptions appOptions = AppOptions.of(APP_ID).withQuietNativeLogs(true).withRefuseInjectedCode(true);
        // -Dparsel.data=<folder> keeps everything (settings, mail, vault, web view data) apart from the real profile: for tests and trying things out.
        String dataOverride = System.getProperty("parsel.data", "");
        if (!dataOverride.isBlank()) {
            appOptions = appOptions.withDataDirectory(Path.of(dataOverride));
        }
        Path dataDir = appOptions.dataDirectory();
        SettingsStore settings = new SettingsStore(dataDir.resolve("settings.json"));

        Application app = Application.create(appOptions);
        App parsel = new App(app, settings, dataDir, dev, smoke, demo);
        try {
            app.run(parsel::start);
        } finally {
            parsel.stopSync().join();
            app.close();
        }
    }

    /** Runs on the UI thread. */
    private void start() {
        app.onSessionEnd(this::onSessionEnd);
        trayAvailable = app.isTraySupported();
        settings.onChange(this::refreshBootScripts);
        Settings saved = settings.get();
        mailWiring = demo ? demoMail() : realMail();
        tray = new TrayController(app, settings, readIcon(), demo ? null : () -> sync.syncAllAsync(), !demo,
                this::emitToMain, this::requestQuit);
        openMainWindow(false, false);
        tray.start(saved.closeToTray());
        if (sync != null) {
            sync.start(Duration.ofMinutes(saved.refreshMinutes()));
        }
    }

    // ------------------------------------------------------------------------------------ services

    private BiConsumer<Rpc, WebWindow> demoMail() {
        opensOnMail = true;
        MailService fake = new FakeMailService();
        return (rpc, window) -> Handlers.register(rpc, fake, null, null, null, null, null);
    }

    /** The real services, shared by every window; only the file dialogs, which belong to a window, are made per window. */
    private BiConsumer<Rpc, WebWindow> realMail() {
        Database database = new Database(dataDir.resolve("mail.db"));
        MailStore store = new MailStore(database);
        Path vaultFile = dataDir.resolve("vault.bin");
        // -Dparsel.vault=true skips the OS keystore and uses the master-password vault (to try it on a machine that has a keystore).
        CredentialBroker credentials = Boolean.getBoolean("parsel.vault")
                ? CredentialBroker.vaultOnly(vaultFile)
                : CredentialBroker.open(APP_ID, vaultFile);
        opensOnMail = !credentials.usesVault() && !store.accountRows().isEmpty();
        sync = new SyncService(store, credentials,
                status -> emitToMain("sync.state", status),
                accountId -> emitToMain("mail.changed", Map.of("account", accountId)));
        AccountService accounts = new AccountService(store, credentials, AutoConfig.online());
        MailService mail = new LocalMailService(store, sync);
        AttachmentService sharedFiles = new AttachmentService(store, credentials, ImapClient::connect, fileChooser(() -> main));
        sync.onNewMail(mails -> {
            // No toast while Parsel is the window in front: the list already shows the mail.
            if (settings.get().notifyNewMail() && !main.isFocused()) {
                NewMailNotifier.show(app, mails, mail1 -> {
                    main.focus();
                    emitToMain("notify.open", Map.of("account", mail1.account(), "message", mail1.messageId()));
                });
            }
        });
        return (rpc, window) -> {
            // One list of picked files for all windows (a composer can move to a window of its own), each with its own dialogs.
            AttachmentService attachments = sharedFiles.forChooser(fileChooser(() -> window));
            SendService send = new SendService(store, credentials, ImapClient::connect, sync::syncAsync, attachments);
            Handlers.register(rpc, mail, accounts, sync, credentials, send, attachments);
        };
    }

    private void emitToMain(String name, Object data) {
        Rpc rpc = mainRpc;
        if (rpc != null) {
            rpc.emit(name, data);
        }
    }

    // ------------------------------------------------------------------------------------ the main window

    /**
     * @param replacement whether this window takes the place of one whose web view was lost
     * @param hidden      true to leave it hidden: the one it replaces was in the tray. UI thread.
     */
    private void openMainWindow(boolean replacement, boolean hidden) {
        Settings saved = settings.get();
        // Hidden until the page says its content is on screen (window.ready, below): while the web view starts, a visible
        // window shows an empty body for a second or two. A timer shows it anyway if the page never answers.
        WindowOptions options = inSavedColours(WindowOptions.defaults()
                .withTitle("Parsel")
                .withSize(WINDOW_WIDTH, WINDOW_HEIGHT)
                .withMinSize(WINDOW_WIDTH, WINDOW_HEIGHT)
                .withMaximized(true)
                .withIcon(readIcon())
                .withDevTools(dev)
                .withSecurity(security(dev))
                .withVisible(false), saved);
        // The window appears at once with the screen's outline drawn by the OS; window.ready puts the page in its place. Not for a
        // window that is to stay hidden in the tray: a placeholder would put it on screen.
        if (opensOnMail && !hidden) {
            options = options.withPlaceholder(Skeleton.of(saved, SHOW_ANYWAY_AFTER));
        }
        WebWindow window = app.createWindow(options);
        if (window.isShowingPlaceholder()) {
            OnScreen.announce(app); // the launcher hands over to the skeleton instead of waiting for the page
        }
        AtomicBoolean shown = new AtomicBoolean(hidden);
        showAnywayLater(window, shown);
        addBootScript(window);

        Rpc rpc = rpcFor(window, dev);
        main = window;
        mainRpc = rpc;
        mainShown = shown;

        CompletableFuture<Void> ready = new CompletableFuture<>();
        registerWindowRpc(window, rpc, replacement, shown, ready);
        registerMainRpc(rpc, window);
        mailWiring.accept(rpc, window);
        // A message in a window of its own: the page asks with jolt.openWindow("/?popout=<id>&folder=<folder>"). Only the main
        // window may ask and only for exactly that address; anything else is refused.
        window.enableOpenWindow(app, this::openPopout);
        tray.attach(window);
        // Asked only when closing would really close: with close to tray on, the button just hides the window.
        window.onCloseRequest(() -> CloseDecision.when(window.askPageToClose()));
        watchWindow(window, ready);

        if (smoke) {
            // collected from the first moment, so the check can report anything the Content-Security-Policy refused
            window.addInitScript("window.__cspViolations = []; document.addEventListener('securitypolicyviolation',"
                    + " (e) => window.__cspViolations.push(e.violatedDirective + ' ' + e.blockedURI));");
        }
        if (dev) {
            window.loadUrl(DEV_SERVER);
        } else {
            window.loadResources(AppResources.classpath("ui"));
        }
        if (smoke) {
            startSmokeCheck(window, ready);
        }
    }

    /** What only the main window's page can ask. */
    private void registerMainRpc(Rpc rpc, WebWindow window) {
        // Asked by the page while it decides about closing: those windows would close with the main one.
        rpc.on("window.unsentElsewhere", call -> Map.of("count", unsentElsewhere(window)));
        rpc.on("settings.setCloseToTray", Enabled.class, p -> {
            tray.setEnabled(p.enabled());
            return Handlers.OK;
        });
        rpc.on("settings.setRefreshMinutes", Minutes.class, p -> {
            int minutes = p.minutes();
            if (!SettingsStore.REFRESH_CHOICES.contains(minutes)) {
                throw RpcException.badParams("unknown refresh interval: " + minutes);
            }
            settings.save(settings.get().withRefreshMinutes(minutes));
            if (sync != null) {
                sync.reschedule(Duration.ofMinutes(minutes));
            }
            return Map.of("ok", true);
        });
        rpc.on("settings.setNotifyNewMail", Enabled.class, p -> {
            settings.save(settings.get().withNotifyNewMail(p.enabled()));
            return Map.of("ok", true);
        });
        // Messages that were on their way back from a window of their own when this page was reloaded (or never reached it).
        rpc.on("compose.orphans", call -> Map.of("tokens",
                drafts.tokens().stream().filter(token -> !composeWindows.containsValue(token)).toList()));
    }

    // ------------------------------------------------------------------------------------ pop-out windows

    /** UI thread. Null refuses the request. */
    private WebWindow openPopout(OpenWindowRequest request) {
        WebWindow opener = main;
        if (request.opener() != opener || !POPOUT_PATH.matcher(request.path()).matches()) {
            return null;
        }
        Settings now = settings.get();
        WebWindow popout = request.createWindow(app, inSavedColours(request.options()
                .withMinSize(POPOUT_MIN_WIDTH, POPOUT_MIN_HEIGHT)
                .withIcon(readIcon())
                .withDevTools(dev)
                .withSecurity(security(dev))
                .withVisible(false), now));
        AtomicBoolean shown = new AtomicBoolean();
        showAnywayLater(popout, shown);
        addBootScript(popout);
        Rpc popoutRpc = rpcFor(popout, dev);
        CompletableFuture<Void> ready = new CompletableFuture<>();
        registerWindowRpc(popout, popoutRpc, false, shown, ready);
        mailWiring.accept(popoutRpc, popout);
        opener.onClosed(popout::close); // the app is going away: so are the messages open in their own windows
        Matcher composing = COMPOSE_PATH.matcher(request.path());
        if (composing.find()) {
            String token = composing.group(1);
            composeWindows.put(popout, token);
            popout.onClosed(() -> {
                composeWindows.remove(popout);
                // Closed without sending or discarding: the message goes back to where it was written.
                if (drafts.has(token)) {
                    try {
                        main.focus();
                        emitToMain("compose.returned", Map.of("token", token));
                    } catch (RuntimeException mainIsGone) {
                        // the whole app is closing
                    }
                }
            });
        } else {
            // A reply written in a message's own window lives only there, so its page is asked first.
            popout.onCloseRequest(() -> CloseDecision.when(popout.askPageToClose()));
        }
        watchWindow(popout, ready);
        if (dev) {
            popout.loadUrl(DEV_SERVER + request.path());
        } else {
            popout.loadResources(AppResources.classpath("ui"), null, ResourceOptions.defaults().withStartPath(request.path()));
        }
        return popout;
    }

    // ------------------------------------------------------------------------------------ every window

    /**
     * Jolt's secure defaults with one change to the Content-Security-Policy of the app's page. Mail bodies are shown in a
     * {@code srcdoc} frame, which inherits the page's policy, so remote images must be allowed here or "Load images" could
     * never show them; the frame's own policy still blocks them until the user asks. (The default's {@code ws://127.0.0.1}
     * source stays: the pop-out windows talk over a Jolt channel.) The dev server is another origin, so the policy must be
     * told to trust it.
     */
    static SecurityPolicy security(boolean dev) {
        SecurityPolicy policy = SecurityPolicy.standard()
                .withCspSource("img-src", "https:")
                // that changed both policies; the error page, shown with loadHtml, has no use for remote images
                .withHtmlContentSecurityPolicy(SecurityPolicy.DEFAULT_HTML_CSP);
        return dev ? policy.withTrustedOrigins(DEV_SERVER) : policy;
    }

    /** What happens when a window's page is in trouble. */
    private void watchWindow(WebWindow window, CompletableFuture<Void> ready) {
        window.onClosed(() -> {
            windows.remove(window);
            unsent.remove(window);
        });
        window.setReloadOnCrash(true);
        window.onCrash(event -> onCrash(window, event));
        window.onLoadFailed(failure -> {
            onLoadFailed(window, failure);
            ready.completeExceptionally(new IllegalStateException("The page failed to load: " + failure));
        });
        window.onBlocked(event -> {
            String url = String.valueOf(event.url());
            LOG.log(System.Logger.Level.WARNING, "Blocked " + event.kind() + ": " + (url.length() > 200 ? url.substring(0, 200) + "..." : url));
        });
    }

    private void onCrash(WebWindow window, CrashEvent event) {
        if (event.reason() == CrashEvent.Reason.UNRESPONSIVE) {
            return; // it may recover; a window whose page does not respond to the close question still closes
        }
        LOG.log(System.Logger.Level.ERROR, "The page crashed: " + event.reason() + " (reloading: " + event.reloading() + ")");
        unsent.remove(window);
        if (event.reason() == CrashEvent.Reason.WEB_VIEW_LOST) {
            if (window == main) {
                replaceMainWindow();
            } else {
                window.close(); // a message being written there is in the stash and comes back to the main window
            }
        } else if (!event.reloading()) {
            showError(window, "The interface keeps crashing", "Close the window and start Parsel again.", null);
        }
        // otherwise the page is loading again
    }

    /** The whole web view is gone, so reloading cannot help: a new main window takes over. */
    private void replaceMainWindow() {
        WebWindow lost = main;
        // hidden after it had been shown: it was in the tray, and a new window must not jump out of it
        boolean inTray = mainShown.get() && !lost.isVisible();
        try {
            if (++newWindows > MAX_NEW_WINDOWS) {
                LOG.log(System.Logger.Level.ERROR, "The web view was lost " + newWindows + " times; closing");
                return;
            }
            openMainWindow(true, inTray);
        } finally {
            lost.close(); // after the new window exists: closing the last window ends the application
        }
    }

    private void onLoadFailed(WebWindow window, LoadFailure failure) {
        LOG.log(System.Logger.Level.ERROR, "Could not load the page " + failure.url() + ": " + failure.reason() + " (" + failure.detail() + ")");
        String text = dev
                ? "Nothing usable answers at " + DEV_SERVER + ". Run \"npm run dev\" in frontend/."
                : "The page could not be loaded (" + failure.detail() + "). Reinstall Parsel.";
        showError(window, "Parsel could not open its interface", text, dev ? failure.url() : null);
    }

    private void showError(WebWindow window, String title, String text, String retryUrl) {
        boolean dark = !"light".equals(settings.get().scheme());
        window.loadHtml(ErrorPage.html(dark, title, text, retryUrl));
        OnScreen.show(app, window);
    }

    /** How many windows other than this one hold a message that was not sent. */
    private int unsentElsewhere(WebWindow window) {
        return (int) unsent.stream().filter(other -> other != window).count();
    }

    /** The tray menu's Quit: the main page is asked first, and its window comes forward only if it has a question. UI thread. */
    private void requestQuit() {
        WebWindow window = main;
        if (quitAsked) {
            window.focus(); // the page already has the question and is not asked again, so only this brings it into sight
            return;
        }
        quitAsked = true;
        window.askPageToClose().thenAccept(quit -> {
            quitAsked = false;
            // Not for a window that was replaced meanwhile: its "yes" only says there was no page left to ask.
            if (quit && window == main) {
                app.quit();
            }
        });
    }

    // ------------------------------------------------------------------------------------ ending

    /** Sign-out, shutdown or termination: stop the sync now, because there may be no later. */
    private void onSessionEnd(SessionEndReason reason) {
        LOG.log(System.Logger.Level.INFO, "The session is ending (" + reason + "): stopping the sync");
        try {
            stopSync().get(SESSION_END_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.log(System.Logger.Level.WARNING, "The sync did not stop in time: " + e);
        }
    }

    /** Stops the sync, once; later calls get the same future. */
    private synchronized CompletableFuture<Void> stopSync() {
        if (closingSync == null) {
            SyncService running = sync;
            closingSync = running == null
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.runAsync(running::close, task -> Thread.ofVirtual().start(task))
                            .exceptionally(e -> {
                                LOG.log(System.Logger.Level.WARNING, "Could not stop the sync: " + e);
                                return null;
                            });
        }
        return closingSync;
    }

    // ------------------------------------------------------------------------------------ appearance

    /** Starts a window in the colours the user last had, so a dark app never flashes white. */
    private static WindowOptions inSavedColours(WindowOptions options, Settings saved) {
        if (saved.scheme() == null) {
            return options;
        }
        return options
                .withTitleBarScheme(saved.scheme().equals("dark") ? ColorScheme.DARK : ColorScheme.LIGHT)
                .withBackgroundColor(saved.backgroundRgb());
    }

    /** What the page reads before its first paint (`window.__PARSEL__`). Every value was validated when it was saved. */
    private String bootScript(Settings saved) {
        return "window.__PARSEL__ = " + GSON.toJson(Map.of(
                "preference", saved.preference(), "accent", saved.accent(),
                "density", saved.density(), "listWidth", saved.listWidth(),
                "closeToTray", saved.closeToTray(), "trayAvailable", trayAvailable,
                "refreshMinutes", saved.refreshMinutes(), "notifyNewMail", saved.notifyNewMail(),
                "demo", demo)) + ";";
    }

    private void addBootScript(WebWindow window) {
        windows.add(window);
        window.setInitScript(BOOT_SCRIPT, bootScript(settings.get()));
    }

    /** A reloaded page must start from what is saved now, not from what was saved when its window was made. */
    private void refreshBootScripts() {
        String script = bootScript(settings.get());
        windows.forEach(window -> window.setInitScript(BOOT_SCRIPT, script));
    }

    /** The RPC of one window: answers its page's calls and pushes events to it. Every window gets its own, so an event goes to that window only. */
    private static Rpc rpcFor(WebWindow window, boolean dev) {
        return ParselRpc.create(dev).attach(window);
    }

    // What the page sends with the calls below; Jolt reads the JSON into these before the handler runs.
    private record Enabled(boolean enabled) {}
    private record Minutes(int minutes) {}
    private record Density(String density) {
        Density { Handlers.required(density, "density"); }
    }
    private record Width(int width) {}
    private record Link(String url) {
        Link { Handlers.required(url, "url"); }
    }
    private record Token(String token) {
        Token { Handlers.required(token, "token"); }
    }
    private record Draft(JsonObject draft) {
        Draft { Handlers.required(draft, "draft"); }
    }
    private record TokenDraft(String token, JsonObject draft) {
        TokenDraft {
            Handlers.required(token, "token");
            Handlers.required(draft, "draft");
        }
    }
    private record Unsent(boolean unsent) {}

    /** What every window's page can ask of Java besides mail: info, its own lifecycle, theme, clipboard paste, opening links. */
    private void registerWindowRpc(WebWindow window, Rpc rpc, boolean replacement, AtomicBoolean shown, CompletableFuture<Void> ready) {
        rpc.on("app.info", call -> Map.of(
                "os", System.getProperty("os.name"),
                "java", System.getProperty("java.version")));
        // A page that was reloaded or replaced took its unsent message with it. Jolt calls this before the new page's calls.
        rpc.onPageReplaced(unsent::remove);
        // The first thing a page does: it is told whether it follows an earlier one (a crash, a reload, a window made again).
        // Counted here and not in onPageReplaced, which also counts an error page that Retry was clicked on.
        AtomicBoolean attached = new AtomicBoolean(replacement);
        rpc.on("window.attach", call -> Map.of("reloaded", attached.getAndSet(true)));
        // The page has its content on screen: now the window can appear without a blank flash. Only the first time: a page
        // reloaded while its window sits in the tray must not bring it out.
        rpc.on("window.ready", call -> {
            if (shown.compareAndSet(false, true)) {
                OnScreen.show(app, window); // the launcher closes once it hears this
            }
            ready.complete(null);
            return Handlers.OK;
        });
        rpc.on("window.unsent", Unsent.class, p -> {
            if (p.unsent()) {
                unsent.add(window);
            } else {
                unsent.remove(window);
            }
            return Handlers.OK;
        });
        registerTheme(rpc, window);
        // A message being written moves to a window of its own through here (see DraftStash).
        rpc.on("compose.stash", Draft.class, p -> Map.of("token", drafts.put(p.draft())));
        // The new window reads the message (it stays here), keeps this copy current while the user types, and drops it when the
        // message is sent or thrown away. Closing the window any other way hands it back to the main window (see openPopout).
        rpc.on("compose.peek", Token.class, p -> drafts.peek(p.token()));
        rpc.on("compose.update", TokenDraft.class, p -> {
            drafts.update(p.token(), p.draft());
            return Handlers.OK;
        });
        rpc.on("compose.discard", Token.class, p -> {
            drafts.discard(p.token());
            return Handlers.OK;
        });
        rpc.on("compose.take", Token.class, p -> drafts.take(p.token()));
        // Used by a message in its own window once it has been archived, deleted or moved away.
        rpc.on("window.close", call -> {
            app.dispatch(window::close);
            return Handlers.OK;
        });
        // The Paste item of the page's context menu (read with Jolt's clipboard API, plain text).
        rpc.on("clipboard.readText", call -> {
            try {
                return Map.of("text", app.clipboard().readText().get().orElse(""));
            } catch (java.util.concurrent.ExecutionException e) {
                throw new UserFacingException("The clipboard could not be read. Use Ctrl+V to paste.", e.getCause());
            }
        });
        // A link clicked in a message. Jolt only opens http, https and mailto, so a mail cannot start a program with a file: or custom link.
        rpc.on("app.openExternal", Link.class, p -> {
            try {
                if (!app.openExternal(new URI(p.url())).get()) {
                    throw new UserFacingException("The system could not open this link.");
                }
            } catch (URISyntaxException e) {
                throw new UserFacingException("This is not a link that can be opened.", e);
            } catch (IllegalArgumentException e) {
                throw new UserFacingException("Only web and email links can be opened.", e);
            } catch (InterruptedException | ExecutionException e) {
                throw new UserFacingException("The system could not open this link.", e);
            }
            return Handlers.OK;
        });
    }

    /** How long to wait for the page before showing the window anyway, so a broken page can never leave the app invisible. */
    private static final Duration SHOW_ANYWAY_AFTER = Duration.ofSeconds(10);

    private void showAnywayLater(WebWindow window, AtomicBoolean shown) {
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(SHOW_ANYWAY_AFTER);
            } catch (InterruptedException e) {
                return;
            }
            if (shown.compareAndSet(false, true)) {
                // Also tells the launcher, which stays on screen until Parsel's window is up (see OnScreen).
                OnScreen.show(app, window);
            }
        });
    }

    /** The window icon: one .ico holding the same picture drawn at 16 to 256 px, so Windows never has to scale it. */
    private static byte[] readIcon() {
        try (InputStream in = App.class.getResourceAsStream("/icon.ico")) {
            return Objects.requireNonNull(in, "icon.ico is missing from the resources").readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The system's file dialogs, owned by the window. Each call waits for the user, so it must not run on the UI thread. */
    private static AttachmentService.FileChooser fileChooser(Supplier<WebWindow> window) {
        return new AttachmentService.FileChooser() {
            @Override
            public Optional<Path> save(String suggestedName) {
                return await(window.get().dialogs().saveFile(FileDialogOptions.defaults().withTitle("Save attachment").withFileName(suggestedName)));
            }

            @Override
            public List<Path> open() {
                return await(window.get().dialogs().openFiles(FileDialogOptions.defaults().withTitle("Attach files")));
            }
        };
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UserFacingException("Interrupted while waiting for the file dialog", e);
        } catch (ExecutionException e) {
            throw new UserFacingException("The file dialog failed: " + e.getCause().getMessage(), e.getCause());
        }
    }

    private void registerTheme(Rpc rpc, WebWindow window) {
        int[][] lastIconColours = {null};
        rpc
                // The page cannot restyle the operating system's title bar, but it can ask Java to.
                .on("window.setTheme", ThemeRequest.Wire.class, wire -> {
                    ThemeRequest theme = ThemeRequest.parse(wire);
                    window.setTitleBarScheme(theme.scheme());
                    window.setTitleBarColors(theme.background(), theme.text());
                    window.setBackgroundColor(theme.background());
                    // The title bar, taskbar and tray icon follow the accent too, with an envelope that is always white (also in dark mode,
                    // where the page uses a dark colour on the accent). Drawn only when the colours changed.
                    int[] colours = {theme.accentColor(), ICON_ENVELOPE};
                    if (!java.util.Arrays.equals(colours, lastIconColours[0])) {
                        lastIconColours[0] = colours;
                        byte[] ico = AppIcon.ico(colours[0], colours[1]);
                        window.setIcon(ico);
                        tray.setIcon(ico);
                    }
                    settings.save(settings.get().withTheme(theme.preference(), theme.accent(),
                            theme.scheme().name().toLowerCase(java.util.Locale.ROOT), theme.background(), theme.text()));
                    return Handlers.OK;
                })
                .on("settings.setDensity", Density.class, p -> {
                    if (!SettingsStore.DENSITIES.contains(p.density())) {
                        throw RpcException.badParams("unknown density: " + p.density());
                    }
                    settings.save(settings.get().withDensity(p.density()));
                    return Handlers.OK;
                })
                .on("settings.setListWidth", Width.class, p -> {
                    int width = p.width();
                    if (width < SettingsStore.LIST_WIDTH_MIN || width > SettingsStore.LIST_WIDTH_MAX) {
                        throw RpcException.badParams("list width out of range: " + width);
                    }
                    settings.save(settings.get().withListWidth(width));
                    return Handlers.OK;
                });
    }

    /** Waits for the page to show its mail, then reports what it rendered and closes the window. */
    private static void startSmokeCheck(WebWindow window, CompletableFuture<Void> ready) {
        Thread.ofVirtual().start(() -> {
            try {
                ready.get(SMOKE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                Thread.sleep(1_000);
                String script = "JSON.stringify({rows: document.querySelectorAll('[data-msg]').length,"
                        + " theme: document.documentElement.dataset.theme,"
                        + " accent: getComputedStyle(document.documentElement).getPropertyValue('--accent').trim(),"
                        + " title: document.title})";
                System.out.println("SMOKE " + window.eval(script).get());
                // Open the first message and look at the reader, including the sandboxed frame the body is shown in.
                window.eval("document.querySelector('[data-msg]').click()").get();
                Thread.sleep(1_500);
                String reader = "(() => { const f = document.querySelector('iframe'); const d = f && f.contentDocument;"
                        + " return JSON.stringify({subject: (document.querySelector('h1') || {}).textContent,"
                        + " sandbox: f && f.getAttribute('sandbox'), frameHeight: f && f.getBoundingClientRect().height,"
                        + " bodyText: d && d.body.innerText.slice(0, 40),"
                        + " bodyColor: d && getComputedStyle(d.body).color, csp: window.__cspViolations}); })()";
                System.out.println("SMOKE reader " + window.eval(reader).get());
            } catch (Exception e) {
                System.out.println("SMOKE failed: " + e);
            } finally {
                window.close();
            }
        });
    }
}
