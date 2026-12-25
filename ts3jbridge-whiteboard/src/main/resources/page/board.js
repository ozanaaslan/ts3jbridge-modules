// The page of the whiteboard. It must run in Chromium 83. Messages to and from the module are lines with tabs, see Board.java.
(function () {
  "use strict";
  var X = window.ExcalidrawLib, h = React.createElement;
  var api = null, root = null, theme = "light", generation = 0;
  var sent = new Map();      // id -> "version nonce" of what the module knows
  var pictures = new Set();  // ids of the files the module knows
  var others = new Map();    // who draws with us, with their pointers
  var timer = 0, pointerTime = 0, loading = false;
  var OPTIONS = { canvasActions: { toggleTheme: false, saveToActiveFile: false } };
  var ALLOWED = ["rectangle", "diamond", "ellipse", "arrow", "line", "freedraw", "text", "image", "frame"];

  function $(id) { return document.getElementById(id); }

  function draw() {
    var D = X.MainMenu.DefaultItems;
    root.render(h(X.Excalidraw, {
      key: generation,
      theme: theme,
      langCode: "en",
      UIOptions: OPTIONS,
      validateEmbeddable: false,
      excalidrawAPI: function (a) { if (a && a !== api) { api = a; setTimeout(function () { ts3jbridge.send("ready"); }, 0); } },
      onChange: function () { if (!timer && !loading) timer = setTimeout(flush, 60); },
      onPointerUpdate: pointer,
      onLinkOpen: function (e, event) { event.preventDefault(); }
    }, h(X.MainMenu, null, h(D.LoadScene), h(D.Export), h(D.SaveAsImage), h(D.ClearCanvas), h(X.MainMenu.Separator), h(D.ChangeCanvasBackground), h(D.Help))));
  }

  // ---- what the user does

  function flush() {
    timer = 0;
    if (!api) return;
    var all = api.getSceneElementsIncludingDeleted(), out = [], size = 0;
    for (var i = 0; i < all.length; i++) {
      var e = all[i], state = e.version + " " + e.versionNonce;
      if (sent.get(e.id) !== state) {
        sent.set(e.id, state);
        var line = [e.id, e.version, e.versionNonce, i ? all[i - 1].id : "", JSON.stringify(e)].join("\t");
        size += line.length;
        out.push(line);
        if (e.type === "image" && e.fileId && !e.isDeleted) picture(e.fileId);
      }
    }
    if (out.length) ts3jbridge.send("E\n" + out.join("\n"));
    if (size > 20000) timer = setTimeout(flush, 250); // a long line while it is drawn: not all of it 16 times a second
  }

  function picture(id) {
    if (pictures.has(id)) return;
    var file = api.getFiles()[id];
    if (!file) { // Excalidraw is still reading it
      setTimeout(function () { picture(id); }, 300);
      return;
    }
    pictures.add(id);
    if (file.mimeType === "image/png" || file.mimeType === "image/jpeg") {
      ts3jbridge.send("F\n" + [id, file.mimeType, file.dataURL].join("\t"));
      return;
    }
    var image = new Image(); // others only take these two kinds
    image.onload = function () {
      var c = document.createElement("canvas"), k = Math.min(1, 2000 / Math.max(image.width || 1000, image.height || 1000));
      c.width = Math.max(1, Math.round((image.width || 1000) * k));
      c.height = Math.max(1, Math.round((image.height || 1000) * k));
      c.getContext("2d").drawImage(image, 0, 0, c.width, c.height);
      ts3jbridge.send("F\n" + [id, "image/png", c.toDataURL("image/png")].join("\t"));
    };
    image.src = file.dataURL;
  }

  function pointer(p) {
    var now = Date.now();
    if (others.size && now - pointerTime > 50) {
      pointerTime = now;
      ts3jbridge.send("P\n" + p.pointer.x.toFixed(1) + "\t" + p.pointer.y.toFixed(1));
    }
  }

  // ---- what comes in

  function merge(lines) {
    if (!api) return;
    var all = api.getSceneElementsIncludingDeleted().slice(), s = api.getAppState(), changed = false;
    var busy = [s.editingElement, s.resizingElement, s.draggingElement].map(function (e) { return e && e.id; });
    lines.forEach(function (line) {
      var p = line.split("\t"), e;
      try { e = JSON.parse(p[4]); } catch (x) { return; }
      if (!e || e.id !== p[0] || e.version !== +p[1] || e.versionNonce !== +p[2] || ALLOWED.indexOf(e.type) < 0) return;
      var at = all.findIndex(function (o) { return o.id === e.id; }), mine = all[at];
      if (mine && (busy.indexOf(e.id) >= 0 || mine.version > e.version || mine.version === e.version && mine.versionNonce <= e.versionNonce)) return;
      e.link = null;
      if (!e.isDeleted) {
        try { e = X.restoreElements([e], null)[0]; } catch (x) { return; }
        if (!e) return;
      }
      sent.set(e.id, e.version + " " + e.versionNonce);
      if (mine) all.splice(at, 1);
      var before = p[3] ? all.findIndex(function (o) { return o.id === p[3]; }) : -1;
      all.splice(before >= 0 ? before + 1 : p[3] ? (mine ? at : all.length) : 0, 0, e);
      changed = true;
    });
    if (changed) api.updateScene({ elements: all, commitToHistory: false });
  }

  function people() {
    if (api) api.updateScene({ collaborators: new Map(others) });
  }

  ts3jbridge.onMessage = function (text) {
    var lines = text.split("\n"), kind = lines.shift(), p = lines.length ? lines[0].split("\t") : [];
    if (kind === "E") {
      merge(lines);
    } else if (kind === "F") {
      pictures.add(p[0]);
      api.addFiles([{ id: p[0], mimeType: p[1], dataURL: p[2], created: Date.now() }]);
    } else if (kind === "P") {
      others.set(p[0], { username: p[1], pointer: { x: +p[2], y: +p[3] }, button: "up" });
      people();
    } else if (kind === "W") { // who is there: id, name
      var now = new Map();
      lines.filter(Boolean).forEach(function (l) { var q = l.split("\t"); now.set(q[0], others.get(q[0]) || { username: q[1] }); });
      others = now;
      people();
    } else if (kind === "S") { // status, connected, button, main button
      $("status").textContent = $("status").title = p[0];
      $("dot").className = p[1] === "1" ? "on" : "";
      $("share").textContent = p[2];
      $("share").style.display = p[2] ? "" : "none";
      $("share").className = p[3] === "1" ? "main" : "";
    } else if (kind === "B") { // another board: everything anew
      clearTimeout(timer);
      timer = 0;
      theme = p[0];
      document.body.className = theme;
      sent.clear(); pictures.clear(); others.clear();
      api = null;
      generation++;
      loading = true;
      draw();
    } else if (kind === "D") { // everything there is has been sent
      loading = false;
      if (api.getSceneElements().length) api.scrollToContent(undefined, { fitToContent: true });
    }
  };

  $("share").onclick = function () { ts3jbridge.send("share"); };
  root = ReactDOM.createRoot($("board"));
  ts3jbridge.send("start");
})();
