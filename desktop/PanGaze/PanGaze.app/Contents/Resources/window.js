// PanGaze for Mac: its own window (Apple's WebKit, the engine Safari uses), no browser needed.
// Run by PanGaze.app with macOS's built-in osascript, so nothing extra is installed or signed.
// The page talks to this window through window.webkit.messageHandlers.pg (see macAppShim in the page):
//   open  - PanGaze pages open in another PanGaze window, everything else in the normal browser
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
    'applicationShouldTerminateAfterLastWindowClosed:': { types: ['bool', ['id']], implementation: function () { return true; } }
  }
});

ObjC.registerSubclass({
  name: 'PGBridge',
  methods: {
    'userContentController:didReceiveScriptMessage:': {
      types: ['void', ['id', 'id']],
      implementation: function (ucc, msg) {
        try { handle(JSON.parse(ObjC.unwrap(msg.body)), msg.webView); } catch (e) { $.NSLog($('PanGaze window: ' + e)); }
      }
    }
  }
});

function handle(m, wv) {
  if (m.cmd === 'open' && m.url) {
    if (isOurs(m.url)) makeWindow(m.url, false); else openOutside(m.url);
  } else if (m.cmd === 'webapp' && m.url) {
    // Spotify / YouTube web versions in their own PanGaze window (one each; reused if already open)
    const key = 'web-' + (m.name || 'site');
    const open = wins.find(w => w.key === key && w.win.isVisible);
    if (open) open.win.makeKeyAndOrderFront(null);
    else makeWindow(m.url, false, key);
  } else if (m.cmd === 'copy') {
    const pb = $.NSPasteboard.generalPasteboard;
    pb.clearContents;
    pb.setStringForType($(String(m.text || '')), $('public.utf8-plain-text'));
  } else if (m.cmd === 'save' && m.b64) {
    const p = $.NSSavePanel.savePanel;
    p.setNameFieldStringValue($(m.name || 'PanGaze download'));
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
    const w = wv.window; if (!w.isNil()) w.setTitle($(m.title || 'PanGaze'));
  }
}

function js(wv, src) { if (wv && !wv.isNil()) wv.evaluateJavaScriptCompletionHandler($(src), null); }

const bridge = $.PGBridge.alloc.init;

function makeWindow(url, main, key) {
  const cfg = $.WKWebViewConfiguration.alloc.init;
  cfg.setMediaTypesRequiringUserActionForPlayback(0);           // videos may start without a click
  cfg.setApplicationNameForUserAgent($('Version/17.0 Safari/605.1.15 PanGazeMac/1'));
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
  win.setTitle($('PanGaze'));
  win.setReleasedWhenClosed(false);
  win.setCollectionBehavior(1 << 7);                               // green button = full screen
  win.setBackgroundColor($.NSColor.colorWithCalibratedRedGreenBlueAlpha(0.05, 0.06, 0.09, 1));
  const fname = main ? 'PanGazeMain' : key ? 'PanGaze-' + key : 'PanGazeHelp';
  if (!win.setFrameAutosaveName($(fname)) || !win.setFrameUsingName($(fname))) win.center;
  if (!main && !key && wins.length) {
    const f = wins[wins.length - 1].win.frame; win.setFrameTopLeftPoint($.NSMakePoint(f.origin.x + 30, f.origin.y + f.size.height - 30));
  }
  wv.loadRequest($.NSURLRequest.requestWithURL($.NSURL.URLWithString($(url))));
  win.makeKeyAndOrderFront(null);
  win.makeFirstResponder(wv);
  wins.push({ win: win, wv: wv, key: key || '' });
  return win;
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
  const a = submenu(bar, 'PanGaze');
  item(a, 'Hide PanGaze', 'hide:', 'h');
  item(a, 'Hide Others', 'hideOtherApplications:', 'h', CMD | ALT);
  item(a, 'Show All', 'unhideAllApplications:', '');
  a.addItem($.NSMenuItem.separatorItem);
  item(a, 'Quit PanGaze', 'terminate:', 'q');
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
  item(v, 'Enter Full Screen', 'toggleFullScreen:', 'f', CMD | CTRL);
  const w = submenu(bar, 'Window');
  item(w, 'Minimise', 'performMiniaturize:', 'm');
  item(w, 'Zoom', 'performZoom:', '');
  item(w, 'Close Window', 'performClose:', 'w');
  app.setWindowsMenu(w);
  app.setMainMenu(bar);
}

try {
  $.NSProcessInfo.processInfo.setProcessName($('PanGaze'));
  app.setActivationPolicy(0);                                      // a normal app: Dock icon and menu bar
  if (ICON) { const ic = $.NSImage.alloc.initWithContentsOfFile($(ICON)); if (!ic.isNil()) app.setApplicationIconImage(ic); }
  const del = $.PGAppDelegate.alloc.init;
  app.setDelegate(del);
  buildMenus();
  makeWindow(START, true);
  app.activateIgnoringOtherApps(true);
  try { app.activate; } catch (e) {}                               // macOS 14+
  try { wins[0].win.orderFrontRegardless; } catch (e) {}
  app.run;
} catch (e) {
  // couldn't make the window on this Mac: fall back to the browser so PanGaze still opens
  console.log('PanGaze window failed, opening the browser instead: ' + e + (e && e.stack ? '\n' + e.stack : ''));
  $.NSLog($('PanGaze window failed, opening the browser instead: ' + e));
  openOutside(START);
  $.exit(3);
}
