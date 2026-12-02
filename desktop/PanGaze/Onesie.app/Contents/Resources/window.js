// Onesie for Mac: its own window (Apple's WebKit, the engine Safari uses), no browser needed.
// Run by Onesie.app with macOS's built-in osascript, so nothing extra is installed or signed.
// The page talks to this window through window.webkit.messageHandlers.pg (see macAppShim in the page):
//   open  - Onesie pages open in another Onesie window, everything else in the normal browser
//   save  - "Save as" box for downloads (backups)       pick - "Open" box for file choosers
//   copy  - put text on the clipboard
ObjC.import('Cocoa');
ObjC.import('WebKit');
ObjC.import('stdlib');

const ENV = $.NSProcessInfo.processInfo.environment;
const envGet = k => { const v = ENV.objectForKey(k); return v.isNil() ? '' : v.js; };
const START = envGet('PG_URL') || 'http://localhost:8899/';
const ORIGIN = START.replace(/^(https?:\/\/[^/]+).*$/, '$1');
const ICON = envGet('PG_ICON');
const app = $.NSApplication.sharedApplication;
const wins = [];

function openOutside(url) { $.NSWorkspace.sharedWorkspace.openURL($.NSURL.URLWithString($(url))); }
function isOurs(url) { return url.indexOf(ORIGIN + '/') === 0 || url === ORIGIN || /^https?:\/\/(localhost|127\.0\.0\.1):8899(\/|$)/.test(url); }

ObjC.registerSubclass({
  name: 'PGAppDelegate',
  methods: {
    'applicationShouldTerminateAfterLastWindowClosed:': { types: ['bool', ['id']], implementation: function () { return true; } },
    // clicking the Dock icon: always bring Onesie's window back into view
    'applicationShouldHandleReopen:hasVisibleWindows:': { types: ['bool', ['id', 'bool']], implementation: function () { showMain(); return true; } }
  }
});

ObjC.registerSubclass({
  name: 'PGBridge',
  methods: {
    'userContentController:didReceiveScriptMessage:': {
      types: ['void', ['id', 'id']],
      implementation: function (ucc, msg) {
        try { handle(JSON.parse(ObjC.unwrap(msg.body)), msg.webView); } catch (e) { $.NSLog($('Onesie window: ' + e)); }
      }
    }
  }
});

function handle(m, wv) {
  if (m.cmd === 'site' && wv) {
    // Spotify / YouTube in this same window, with a "‹ Onesie" bar to come back
    const target = m.name === 'youtube' ? 'https://www.youtube.com/' : 'https://open.spotify.com/';
    const w = wins.find(x => x.wv.isEqual(wv));
    if (w) showBar(w, m.name === 'youtube' ? 'YouTube' : 'Spotify');
    wv.loadRequest($.NSURLRequest.requestWithURL($.NSURL.URLWithString($(target))));
    return;
  }
  if (m.cmd === 'open' && m.url) {
    if (isOurs(m.url)) makeWindow(m.url, false); else openOutside(m.url);
  } else if (m.cmd === 'copy') {
    const pb = $.NSPasteboard.generalPasteboard;
    pb.clearContents;
    pb.setStringForType($(String(m.text || '')), $('public.utf8-plain-text'));
  } else if (m.cmd === 'save' && m.b64) {
    const p = $.NSSavePanel.savePanel;
    p.setNameFieldStringValue($(m.name || 'Onesie download'));
    p.setDirectoryURL($.NSURL.fileURLWithPath($(($.NSHomeDirectory().js) + '/Downloads')));
    if (p.runModal === 1) {
      const d = $.NSData.alloc.initWithBase64EncodedStringOptions($(m.b64), 0);
      const ok = d.writeToURLAtomically(p.URL, true);
      js(wv, 'window.__pgSaved && window.__pgSaved(' + (ok ? 'true' : 'false') + ')');
    }
  } else if (m.cmd === 'pick' && m.id) {
    const p = $.NSOpenPanel.openPanel;
    p.setCanChooseFiles(true); p.setCanChooseDirectories(false); p.setAllowsMultipleSelection(false);
    if (p.runModal === 1) {
      const u = p.URLs.objectAtIndex(0);
      const d = $.NSData.dataWithContentsOfURL(u);
      if (d.isNil()) return;
      js(wv, 'window.__pgFile(' + JSON.stringify(m.id) + ',' + JSON.stringify(u.lastPathComponent.js) + ',"' + d.base64EncodedStringWithOptions(0).js + '")');
    }
  } else if (m.cmd === 'title' && wv) {
    const w = wv.window; if (!w.isNil()) w.setTitle($(m.title || 'Onesie'));
  }
}

function js(wv, src) { if (wv && !wv.isNil()) wv.evaluateJavaScriptCompletionHandler($(src), null); }

const bridge = $.PGBridge.alloc.init;

// "‹ Onesie" (button under the title bar, View menu, Shift-Command-H): back to Onesie's Home in the same window
ObjC.registerSubclass({
  name: 'PGHome',
  methods: {
    'pgHome:': { types: ['void', ['id']], implementation: function (sender) {
      try {
        let w = null;
        const sw = sender && !sender.isNil() && sender.respondsToSelector('window') ? sender.window : null;
        if (sw && !sw.isNil()) w = wins.find(x => x.win.isEqual(sw));
        if (!w) { const k = app.keyWindow; if (!k.isNil()) w = wins.find(x => x.win.isEqual(k)); }
        if (!w) w = wins[0];
        if (!w) return;
        if (w.bar) w.bar.setHidden(true);
        w.wv.loadRequest($.NSURLRequest.requestWithURL($.NSURL.URLWithString($(START))));
        w.win.setTitle($('Onesie'));
      } catch (e) { $.NSLog($('Onesie home: ' + e)); }
    } },
    // View → Open in Firefox: the same Onesie in Firefox (or the normal browser if there's no Firefox)
    'pgFirefox:': { types: ['void', ['id']], implementation: function () {
      try {
        const ws = $.NSWorkspace.sharedWorkspace, u = $.NSURL.URLWithString($(START));
        const ffApp = ws.URLForApplicationWithBundleIdentifier($('org.mozilla.firefox'));
        if (!ffApp.isNil()) ws.openURLsWithApplicationAtURLConfigurationCompletionHandler($.NSArray.arrayWithObject(u), ffApp, $.NSWorkspaceOpenConfiguration.configuration, null);
        else ws.openURL(u);
      } catch (e) { openOutside(START); }
    } }
  }
});
const home = $.PGHome.alloc.init;

function showBar(w, name) {
  w.win.setTitle($(name + ' · Onesie'));
  if (w.bar) { w.label.setStringValue($(name)); w.bar.setHidden(false); return; }
  const H = 40;
  const view = $.NSView.alloc.initWithFrame($.NSMakeRect(0, 0, 600, H));
  const b = $.NSButton.buttonWithTitleTargetAction($('‹  Onesie'), home, 'pgHome:');
  b.setBezelStyle(1);                                   // rounded push button
  b.setFrame($.NSMakeRect(12, 6, 130, 28));
  b.setToolTip($('Back to Onesie (Shift-Command-H)'));
  view.addSubview(b);
  const label = $.NSTextField.labelWithString($(name));
  label.setTextColor($.NSColor.secondaryLabelColor);
  label.setFrame($.NSMakeRect(156, 11, 300, 18));
  view.addSubview(label);
  const acc = $.NSTitlebarAccessoryViewController.alloc.init;
  acc.setView(view);
  acc.setLayoutAttribute(4);                            // a strip under the title bar, never over the site
  w.win.addTitlebarAccessoryViewController(acc);
  w.bar = acc; w.label = label;
}

function makeWindow(url, main, key) {
  const cfg = $.WKWebViewConfiguration.alloc.init;
  cfg.setMediaTypesRequiringUserActionForPlayback(0);           // videos may start without a click
  cfg.setApplicationNameForUserAgent($('Version/17.0 Safari/605.1.15 PanGazeMac/2'));   // 2: can show Spotify / YouTube in this window
  const pr = cfg.preferences;
  try { pr.setElementFullscreenEnabled(true); } catch (e) {}       // macOS 12.3+
  try { pr.setValueForKey($.NSNumber.numberWithBool(true), $('fullScreenEnabled')); } catch (e) {}
  try { pr.setValueForKey($.NSNumber.numberWithBool(true), $('developerExtrasEnabled')); } catch (e) {}  // right-click → Inspect Element
  cfg.userContentController.addScriptMessageHandlerName(bridge, $('pg'));
  const vis = $.NSScreen.mainScreen.visibleFrame;
  const W = main ? Math.min(1440, vis.size.width * 0.9) : Math.min(1000, vis.size.width * 0.7);
  const H = main ? Math.min(900, vis.size.height * 0.9) : Math.min(800, vis.size.height * 0.85);
  const rect = $.NSMakeRect(0, 0, W, H);
  const win = $.NSWindow.alloc.initWithContentRectStyleMaskBackingDefer(rect, 1 | 2 | 4 | 8, 2, false);
  const wv = $.WKWebView.alloc.initWithFrameConfiguration(rect, cfg);
  wv.setAutoresizingMask(2 | 16);
  try { wv.setValueForKey($.NSNumber.numberWithBool(false), $('drawsBackground')); } catch (e) {}
  win.setContentView(wv);
  win.setTitle($('Onesie'));
  win.setReleasedWhenClosed(false);
  win.setCollectionBehavior(1 << 7);                               // green button = full screen
  win.setBackgroundColor($.NSColor.colorWithCalibratedRedGreenBlueAlpha(0.05, 0.06, 0.09, 1));
  const fname = main ? 'PanGazeMain' : key ? 'PanGaze-' + key : 'PanGazeHelp';
  if (!win.setFrameAutosaveName($(fname)) || !win.setFrameUsingName($(fname))) win.center;
  win.setRestorable(false);          // macOS mustn't put it back somewhere odd (another Space, full screen) from last time
  fitOnScreen(win, W, H);
  if (!main && !key && wins.length) {
    const f = wins[wins.length - 1].win.frame; win.setFrameTopLeftPoint($.NSMakePoint(f.origin.x + 30, f.origin.y + f.size.height - 30));
  }
  wv.loadRequest($.NSURLRequest.requestWithURL($.NSURL.URLWithString($(url))));
  win.makeKeyAndOrderFront(null);
  win.makeFirstResponder(wv);
  wins.push({ win: win, wv: wv, key: key || '' });
  return win;
}

/** A remembered position that's now off every screen (another display, a different resolution) or tiny: start afresh. */
function fitOnScreen(win, W, H) {
  try {
    const f = win.frame;
    const sc = win.screen;
    if (sc.isNil() || f.size.width < 480 || f.size.height < 320) {
      win.setFrameDisplay($.NSMakeRect(0, 0, W, H), true);
      win.center;
      return;
    }
    const v = sc.visibleFrame;
    if (f.origin.x + 80 > v.origin.x + v.size.width || f.origin.x + f.size.width < v.origin.x + 80 ||
        f.origin.y + 80 > v.origin.y + v.size.height || f.origin.y + f.size.height < v.origin.y + 80) win.center;
  } catch (e) { win.center; }
}

/** Bring the main Onesie window into view (Dock icon, or the app starting). */
function showMain() {
  try {
    const w = wins[0]; if (!w) return;
    if (w.win.isMiniaturized) w.win.deminiaturize(null);
    w.win.makeKeyAndOrderFront(null);
    w.win.orderFrontRegardless;
    app.activateIgnoringOtherApps(true);
  } catch (e) {}
}

function item(menu, title, action, key, mods) {
  const it = $.NSMenuItem.alloc.initWithTitleActionKeyEquivalent($(title), action, $(key || ''));
  if (mods !== undefined) it.setKeyEquivalentModifierMask(mods);
  menu.addItem(it);
  return it;
}
function submenu(bar, title) {
  const top = $.NSMenuItem.alloc.initWithTitleActionKeyEquivalent($(title), null, $(''));
  const m = $.NSMenu.alloc.initWithTitle($(title));
  top.setSubmenu(m); bar.addItem(top);
  return m;
}

function buildMenus() {
  const CMD = 1 << 20, SHIFT = 1 << 17, ALT = 1 << 19, CTRL = 1 << 18;
  const bar = $.NSMenu.alloc.initWithTitle($('Main'));
  const a = submenu(bar, 'Onesie');
  item(a, 'Hide Onesie', 'hide:', 'h');
  item(a, 'Hide Others', 'hideOtherApplications:', 'h', CMD | ALT);
  item(a, 'Show All', 'unhideAllApplications:', '');
  a.addItem($.NSMenuItem.separatorItem);
  item(a, 'Quit Onesie', 'terminate:', 'q');
  const e = submenu(bar, 'Edit');
  item(e, 'Undo', 'undo:', 'z');
  item(e, 'Redo', 'redo:', 'z', CMD | SHIFT);
  e.addItem($.NSMenuItem.separatorItem);
  item(e, 'Cut', 'cut:', 'x');
  item(e, 'Copy', 'copy:', 'c');
  item(e, 'Paste', 'paste:', 'v');
  item(e, 'Select All', 'selectAll:', 'a');
  const v = submenu(bar, 'View');
  item(v, 'Reload', 'reload:', 'r');
  item(v, 'Back', 'goBack:', '[');
  item(v, 'Forward', 'goForward:', ']');
  const hm = item(v, 'Back to Onesie', 'pgHome:', 'h', CMD | SHIFT);
  hm.setTarget(home);
  const ff = item(v, 'Open in Firefox', 'pgFirefox:', 'f', CMD | SHIFT);
  ff.setTarget(home);
  item(v, 'Enter Full Screen', 'toggleFullScreen:', 'f', CMD | CTRL);
  const w = submenu(bar, 'Window');
  item(w, 'Minimise', 'performMiniaturize:', 'm');
  item(w, 'Zoom', 'performZoom:', '');
  item(w, 'Close Window', 'performClose:', 'w');
  app.setWindowsMenu(w);
  app.setMainMenu(bar);
}

try {
  $.NSProcessInfo.processInfo.setProcessName($('Onesie'));
  app.setActivationPolicy(0);                                      // a normal app: Dock icon and menu bar
  if (ICON) { const ic = $.NSImage.alloc.initWithContentsOfFile($(ICON)); if (!ic.isNil()) app.setApplicationIconImage(ic); }
  const del = $.PGAppDelegate.alloc.init;
  app.setDelegate(del);
  buildMenus();
  makeWindow(START, true);
  app.activateIgnoringOtherApps(true);
  try { app.activate; } catch (e) {}                               // macOS 14+
  try { wins[0].win.orderFrontRegardless; } catch (e) {}
  // clicking the Onesie app again while this window is open: the launcher leaves a note, and the window comes forward
  const SHOW = envGet('PG_SHOW');
  if (SHOW) $.NSTimer.scheduledTimerWithTimeIntervalRepeatsBlock(0.7, true, () => {
    try { const fm = $.NSFileManager.defaultManager; if (fm.fileExistsAtPath($(SHOW))) { fm.removeItemAtPathError($(SHOW), null); showMain(); } } catch (e) {}
  });
  app.run;
} catch (e) {
  // couldn't make the window on this Mac: fall back to the browser so Onesie still opens
  console.log('Onesie window failed, opening the browser instead: ' + e + (e && e.stack ? '\n' + e.stack : ''));
  $.NSLog($('Onesie window failed, opening the browser instead: ' + e));
  openOutside(START);
  $.exit(3);
}
