"use strict";
(function () {
  var $ = function (id) { return document.getElementById(id); }, el = format.el, list = $("list"), over = $("over");
  var shown = {}, status = {}, options = {}, last = null, playing = null, toastTimer;
  var MOST = 400, AT_ONCE = 50, most = MOST; // messages, as in ChatModule, and how many are built at once
  var top = 0; // where the list was
  var reading = false; // something older, so nothing may scroll away from it
  var delivered = null; // the newest message of which that is shown
  var more = false, asked = false; // whether there are still older ones elsewhere, and are on their way
  var callFor = 0; // how long a request for a call counts
  var older = []; // messages that are only built when the user scrolls up to them

  function button(text, main, action) {
    var b = el("button", main ? "main" : "", text);
    b.onclick = action;
    return b;
  }

  /** Only a symbol; what it does is said when the mouse is over it, and to screen readers. */
  function tool(b, name, title) {
    b.textContent = "";
    b.className = "tool";
    b.append(icon(name));
    if (title) b.title = title;
    b.setAttribute("aria-label", b.title);
    return b;
  }

  function atEnd() { return list.scrollHeight - list.scrollTop - list.clientHeight < 60; }
  function toEnd() { list.scrollTop = list.scrollHeight; }

  function time(t) { var d = new Date(t); return ("0" + d.getHours()).slice(-2) + ":" + ("0" + d.getMinutes()).slice(-2); }

  function day(t) {
    var d = new Date(t), today = new Date(), yesterday = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1);
    if (d.toDateString() === today.toDateString()) return "Today";
    return d.toDateString() === yesterday.toDateString() ? "Yesterday" : d.toLocaleDateString([], { weekday: "long", day: "numeric", month: "long", year: "numeric" });
  }

  function sameDay(a, b) { return new Date(a.time).toDateString() === new Date(b.time).toDateString(); }

  function percent(f) { return Math.round(f.part * 1000) / 10 + "%"; }

  /**
   * Every frame of a GIF makes the desktop put the whole window together again, on Linux with Wayland even through a second
   * program. So it plays for some seconds when it comes into view, and as long as the mouse is over it.
   */
  var PLAYS = 8000;
  var seen = new IntersectionObserver(function (all) {
    all.forEach(function (e) { if (e.isIntersecting) e.target.play(); else e.target.rest(); });
  });

  function calm(p, box) {
    var still = el("canvas", p.className), timer = 0, over = false;
    still.onclick = function () { if (p.onclick) p.onclick(); };
    box.rest = function () {
      clearTimeout(timer);
      if (still.isConnected || !p.naturalWidth || !p.clientWidth) return;
      still.width = Math.round(p.clientWidth * devicePixelRatio);
      still.height = Math.round(p.clientHeight * devicePixelRatio);
      still.getContext("2d").imageSmoothingQuality = "high";
      still.getContext("2d").drawImage(p, 0, 0, still.width, still.height);
      still.style.width = p.clientWidth + "px"; // nothing moves in the chat
      still.style.height = p.clientHeight + "px";
      p.replaceWith(still);
    };
    box.play = function () {
      clearTimeout(timer);
      if (still.isConnected) still.replaceWith(p);
      if (!over) timer = setTimeout(box.rest, PLAYS);
    };
    box.addEventListener("mouseenter", function () { over = true; box.play(); });
    box.addEventListener("mouseleave", function () { over = false; box.play(); });
    seen.observe(box);
  }

  function file(m, box) {
    var f = m.file;
    if (!f.path && box.picture) { // the user does not want to see pictures any more
      box.picture.remove();
      box.picture = null;
    }
    if (box.card && f.part >= 0 && box.look === JSON.stringify([f.path, f.name, f.acts])) { // only the progress is new
      box.card.querySelector(".state").textContent = f.status;
      box.card.querySelector(".bar i").style.width = percent(f);
      return;
    }
    box.look = f.part >= 0 ? JSON.stringify([f.path, f.name, f.acts]) : "";
    while (box.lastChild && box.lastChild !== box.sound && box.lastChild !== box.picture) box.lastChild.remove(); // a sound that is taken out stops
    var there = f.path && f.kind !== "file" && f.part < 0; // the picture or sound itself is shown
    box.className = !there ? "card" : f.kind === "sound" ? "card sound" : "shot";
    if (f.path && f.kind === "sound") {
      if (!box.sound) box.sound = player(f.path);
      box.append(box.sound);
    } else if (f.path && f.kind !== "file") {
      if (!box.picture) {
        var p = el("img", "pic");
        p.onload = function () { if (!reading) toEnd(); };
        p.onclick = function () { shot(f.path); };
        p.decoding = "async";
        p.src = f.small || f.path;
        box.picture = el("div", "corners");
        box.picture.append(p);
        box.alt = p;
        calm(p, box.picture); // the names of the files do not tell which of them move
      }
      box.alt.alt = f.name;
      box.append(box.picture);
    }
    var card = el("div", there ? "file slim" : "file"), name = el("b", "", f.name);
    name.title = f.name;
    if (!there) card.append(icon("file", 26));
    card.append(name, el("div", "state", f.status));
    if (f.part >= 0) {
      var bar = el("div", "bar"), i = el("i");
      i.style.width = percent(f);
      bar.append(i);
      card.append(bar);
    }
    if (f.acts.length) {
      var acts = el("div", "acts");
      f.acts.forEach(function (a) { acts.append(act(m, a, card)); });
      card.append(acts);
    }
    box.card = card;
    box.append(card);
  }

  function act(m, a, card) {
    var b = button(a[1], a[2], function () { ts3jbridge.send("act\n" + m.id + "\n" + a[0]); });
    return ICONS[a[0]] ? tool(b, a[0], a[1]) : b;
  }

  function length(s) { s = Math.floor(s) || 0; return Math.floor(s / 60) + ":" + ("0" + s % 60).slice(-2); }

  function player(path) {
    var box = el("div", "player"), a = new Audio(), seek = el("input"), at = el("small", "", "0:00");
    var play = button("", true, function () {
      if (a.paused) { if (playing && playing !== a) playing.pause(); playing = a; a.play(); } else a.pause();
    });
    play.title = "Play";
    seek.type = "range"; seek.min = 0; seek.max = 1000; seek.value = 0; seek.title = "Position";
    function show() {
      var part = a.duration ? a.currentTime / a.duration : 0;
      seek.value = part * 1000;
      seek.style.setProperty("--at", part * 100 + "%");
      at.textContent = length(a.currentTime) + " / " + length(a.duration);
      box.classList.toggle("on", !a.paused);
      play.title = a.paused ? "Play" : "Pause";
    }
    a.preload = "metadata";
    a.src = path;
    ["timeupdate", "loadedmetadata", "play", "pause", "ended"].forEach(function (e) { a.addEventListener(e, show); });
    a.onerror = function () { at.textContent = "Cannot be played here"; play.disabled = true; };
    seek.oninput = function () { if (a.duration) a.currentTime = seek.value / 1000 * a.duration; };
    box.audio = a;
    box.append(play, seek, at);
    return box;
  }

  function face(m) {
    var hue = 0;
    for (var i = 0; i < m.uid.length; i++) hue = (hue * 31 + m.uid.charCodeAt(i)) % 360;
    var f = el("div", "face", (Array.from(m.name.replace(/[^\p{L}\p{N}]/gu, ""))[0] || "?").toUpperCase());
    f.style.background = "hsl(" + hue + ",32%,43%)";
    if (m.face) {
      var p = el("img");
      p.src = m.face;
      p.alt = "";
      p.onerror = function () { p.remove(); };
      f.append(p);
    }
    return f;
  }

  /** Somebody wrote shadow://callme and would like to be called. */
  function callMe(m) {
    var box = el("div", "card call"), text = el("div"), acts = el("div", "acts");
    text.append(el("b", "", m.own ? "You would like to be called" : m.name + " would like you to call"),
      el("div", "state", m.own ? "Whoever accepts calls you, and you still have to agree." : "A private call outside of the server. It connects you directly, so " + m.name + " could see your IP address after accepting."));
    box.append(icon("call", 22), text);
    var left = m.time + callFor - Date.now(), expire = function () {
      text.firstChild.textContent = m.own ? "Your request for a call has expired" : m.name + " wanted to be called";
      text.lastChild.textContent = m.own ? "Write shadow://callme again if you still have time." : "This request has expired.";
      acts.remove();
    };
    if (left <= 0) { expire(); return box; }
    setTimeout(expire, left);
    if (!m.own) {
      acts.append(button("Call", true, function () { ts3jbridge.send("shadow-call\n" + m.id + "\nshadow://callme"); }), button("No", false, function () { acts.remove(); }));
      box.append(acts);
    }
    return box;
  }

  /** With a place for many at once: they are laid out together afterwards, and not one after the other. */
  function put(m, many) {
    for (var i = 0; i < older.length; i++) {
      if (older[i].id === m.id) { older[i] = m; return; }
    }
    var stick = !!many || atEnd(), box = shown[m.id], fresh = !box;
    if (fresh) {
      box = shown[m.id] = el("div");
      box.message = m;
      box.className = "m" + (last && follows(m, last) ? " more" : "");
      if (!last || !sameDay(m, last)) box.append(el("div", "day", day(m.time)));
      var who = el("div", "who");
      who.append(el("b", "", m.name), el("small", "", time(m.time)));
      box.title = time(m.time);
      box.head = who;
      box.append(face(m), who);
      if (m.text) {
        var call = format.shadow && /shadow:\/\/callme(?![\w.-])/i.test(m.text);
        if (!call || !/^\s*(\[url\])?shadow:\/\/callme\/?(\[\/url\])?\s*$/i.test(m.text)) box.append(format.message(m.text, m));
        if (call) box.append(callMe(m));
      }
      box.body = el("div", "card");
      box.body.hidden = !m.file;
      box.state = el("div", "state");
      box.append(box.body, box.state);
      last = m;
      (many || list).append(box);
      if (!many && older.length + list.children.length > most && older.length) older.shift();
      else if (!many) while (list.children.length > most) { // the module does not know the oldest any more either
        delete shown[list.firstChild.message.id];
        list.firstChild.remove();
        list.firstChild.classList.remove("more"); // the name was at the one before
      }
    }
    if (m.file) {
      var focus = document.activeElement && box.body.contains(document.activeElement) ? document.activeElement.title || document.activeElement.textContent : null;
      file(m, box.body);
      if (focus) box.body.querySelectorAll("button").forEach(function (b) { if ((b.title || b.textContent) === focus) b.focus(); });
    }
    box.state.textContent = m.state || "";
    box.state.hidden = !m.state;
    if (m.own && m.state === "Delivered") { // it is enough below the newest one
      if (delivered && delivered !== box && delivered.message.time <= m.time) delivered.state.hidden = delivered.state.textContent === "Delivered";
      if (!delivered || delivered.message.time <= m.time) delivered = box; else box.state.hidden = true;
    }
    if (!many && (stick || (fresh && m.own))) toEnd();
  }

  /** Near the top there have to be more. */
  function want() {
    if (list.scrollTop >= 1.5 * list.clientHeight) return;
    if (older.length) build();
    else if (more && !asked) { asked = true; ts3jbridge.send("older"); }
  }

  /** Builds the newest of the older ones, over what is there. */
  function build() {
    var some = older.splice(-AT_ONCE), all = document.createDocumentFragment(), newest = last, first = list.firstChild;
    last = null;
    some.forEach(function (m) { put(m, all); });
    if (first && last && first.message) {
      if (follows(first.message, last)) first.classList.add("more");
      if (sameDay(first.message, last) && first.querySelector(".day")) first.querySelector(".day").remove();
    }
    var height = list.scrollHeight, top = list.scrollTop;
    list.insertBefore(all, first);
    if (newest) {
      last = newest;
      list.scrollTop = top + list.scrollHeight - height;
    }
  }

  function follows(m, before) { return before.uid === m.uid && before.own === m.own && m.time - before.time < 300000; }

  function ask(text, buttons) {
    var row = el("div");
    row.append(el("span", "", text));
    buttons.forEach(function (b) { row.append(b); });
    $("asks").append(row);
  }

  function showStatus(s) {
    status = s;
    $("lock").className = s.lock;
    $("lock").textContent = "";
    if (s.lock === "open") $("lock").append(icon("open", 14));
    $("status").textContent = s.text;
    $("status").title = s.text;
    $("connect").textContent = s.action || "";
    $("connect").hidden = !s.action;
    $("attach").hidden = !s.attach;
    $("asks").textContent = "";
    s.asks.forEach(function (a) {
      var say = function (what) { return function () { ts3jbridge.send(what + "\n" + a.uid); }; };
      ask(a.name + " wants to connect directly, encrypted and without the server. " + a.name + " could then see your IP address.",
        [button("Connect", true, say("agree")), button("Always", false, say("always")), button("No", false, say("decline"))]);
    });
    if (s.lock === "bad") {
      ask(s.name + " has another key than before. That happens after a new installation, or if somebody pretends to be " + s.name + ". Ask " + s.name + ", best by voice. Nothing is sent until then.",
        [button("Compare numbers", false, function () { numbers(); }), button("Trust the new key", false, function () { ts3jbridge.send("key\nknown"); })]);
    }
  }

  // ---- things over the messages

  function close() { over.hidden = true; over.className = ""; over.textContent = ""; }

  function open(title, more) {
    close();
    var top = el("div", "top");
    top.append(el("b", "", title));
    (more || []).forEach(function (b) { top.append(b); });
    top.append(button("Close", false, close));
    over.append(top);
    over.hidden = false;
  }

  function shot(path) {
    close();
    var p = el("img");
    p.src = path;
    over.className = "shot";
    over.append(p);
    over.onclick = function () { over.onclick = null; close(); };
    over.hidden = false;
  }

  function numbers() {
    open("Is it really " + status.name + "?");
    over.append(el("div", "", "Read this number to each other, best by voice. If it is the same for both of you, nobody is in between."), el("div", "number", status.number));
    over.append(button("It is the same", true, function () { ts3jbridge.send("key\nverified"); close(); }), " ", button("Disconnect", false, function () { ts3jbridge.send("leave"); close(); }));
  }

  var GIPHY = /^\s*https?:\/\/([\w-]+\.)?giphy\.com\/\S+\s*$/i, fillGifs = null;

  function gifs() {
    var search = el("input"), help = el("div", "none", "Search opens giphy.com in your browser. Copy the link of a GIF there and paste it here, or into the field where you write."), all = el("div", "gifs"), known = [];
    var go = button("Search on Giphy", true, function () {
      if (GIPHY.test(search.value)) ts3jbridge.send("gif-link\n" + search.value.trim()); else ts3jbridge.send("gif-search\n" + search.value.trim());
    });
    search.placeholder = "Search, or paste a link from Giphy";
    open("", [go]);
    over.querySelector("b").replaceWith(search);
    search.style.flex = "1";
    function fill() {
      var link = GIPHY.test(search.value), q = link ? "" : search.value.trim().toLowerCase();
      go.textContent = link ? "Send" : "Search on Giphy";
      all.textContent = "";
      known.filter(function (g) { return g.name.indexOf(q) >= 0; }).forEach(function (g) {
        var box = el("div"), p = el("img"), send = button("", false, function () { ts3jbridge.send("gif\n" + g.file); });
        p.loading = "lazy";
        p.src = g.path;
        p.alt = g.name;
        send.title = g.name;
        send.append(p);
        var drop = button("\u00d7", false, function () { ts3jbridge.send("gif-forget\n" + g.file); });
        drop.className = "drop";
        drop.title = "Remove from this list";
        box.append(send, drop);
        all.append(box);
        calm(p, send);
      });
    }
    fillGifs = function (list) { known = list; if (all.isConnected) fill(); };
    search.oninput = fill;
    search.onkeydown = function (e) { if (e.key === "Enter") go.click(); };
    over.append(help, all);
    search.focus();
    ts3jbridge.send("gifs");
  }

  function emojis() {
    var search = el("input"), all = el("div");
    search.placeholder = "Search";
    open("", []);
    over.querySelector("b").replaceWith(search);
    search.style.flex = "1";
    function fill() {
      all.textContent = "";
      var q = search.value.trim().toLowerCase().replace(/\s+/g, "_");
      EMOJI.forEach(function (g) {
        var hits = g[1].filter(function (e) { return e[0].indexOf(q) >= 0; });
        if (!hits.length) return;
        var grid = el("div", "grid");
        hits.forEach(function (e) {
          var b = button(e[1], false, function () { ts3jbridge.send("insert\n" + e[1]); });
          b.title = ":" + e[0] + ":";
          grid.append(b);
        });
        all.append(el("div", "none", g[0]), grid);
      });
    }
    search.oninput = fill;
    fill();
    over.append(all);
    search.focus();
  }

  function code() {
    var lang = el("input"), text = el("textarea");
    lang.placeholder = "Language";
    lang.size = 10;
    text.spellcheck = false;
    function send() {
      if (!text.value.trim()) return;
      ts3jbridge.send("say\n```" + lang.value.replace(/[^\w+#.-]/g, "") + "\n" + text.value.replace(/```/g, "'''") + "\n```");
    }
    open("Code", [lang, button("Send", true, send)]);
    text.onkeydown = function (e) {
      if (e.key === "Tab" && !e.shiftKey) { e.preventDefault(); document.execCommand("insertText", false, "    "); }
      if (e.key === "Enter" && e.ctrlKey) send();
    };
    over.append(text);
    text.focus();
  }

  function settings() {
    open("Settings");
    [["pictures", "Show pictures and GIFs in the chat"], ["auto", "Download pictures and GIFs of trusted people automatically"], ["auto-sounds", "Download sounds of trusted people automatically"]].forEach(function (o) {
      var line = el("label"), check = el("input");
      check.type = "checkbox";
      check.checked = !!options[o[0]];
      check.onchange = function () { options[o[0]] = check.checked; ts3jbridge.send("set\n" + o[0] + "\n" + check.checked); };
      line.append(check, o[1]);
      over.append(line);
    });
    over.append(el("div", "none", "Trusted people are those you always accept, and your TeamSpeak friends. Everything else waits for your click. More settings are in the Module Manager."));
  }

  ["attach", "emoji", "gif", "code", "settings"].forEach(function (n) { tool($(n), n); });
  $("settings").onclick = settings;
  $("attach").onclick = function () { ts3jbridge.send("attach"); };
  $("gif").onclick = gifs;
  $("emoji").onclick = emojis;
  $("code").onclick = code;
  $("connect").onclick = function () { if (status.action === "Verify") numbers(); else ts3jbridge.send(status.lock ? "leave" : "agree"); };
  document.addEventListener("keydown", function (e) {
    if (e.key === "Escape") { over.onclick = null; close(); return; }
    if (e.key === "c" && e.ctrlKey && String(getSelection())) { ts3jbridge.send("copy\n" + String(getSelection())); return; }
    if (/^(INPUT|TEXTAREA|AUDIO|BUTTON)$/.test(document.activeElement.tagName) || e.ctrlKey || e.altKey || e.metaKey || e.key.length !== 1) return;
    e.preventDefault();
    ts3jbridge.send("insert\n" + e.key); // writing always goes to TeamSpeak's field
  });
  list.addEventListener("scroll", function () {
    want();
    if (atEnd()) reading = false;
    else if (list.scrollTop < top - 2) reading = true; // not if only a picture made everything longer
    top = list.scrollTop;
  }, { passive: true });
  window.addEventListener("resize", function () { if (last && !reading) toEnd(); });

  var handlers = {
    theme: function (d) { Object.keys(d.colors).forEach(function (k) { document.documentElement.style.setProperty("--" + k, d.colors[k]); }); },
    open: function (d) {
      close();
      if (playing) { playing.pause(); playing = null; }
      shown = {};
      last = null;
      delivered = null;
      list.textContent = "";
      if (!d.messages.length) list.append(el("div", "none", d.hint));
      older = d.messages;
      reading = false;
      most = d.all ? Infinity : MOST;
      more = !!d.more;
      asked = false;
      build();
      toEnd();
      want();
    },
    before: function (d) {
      more = d.more;
      asked = false;
      older = d.messages.concat(older);
      want();
    },
    put: function (d) {
      if (!last) list.textContent = "";
      put(d.message);
    },
    status: showStatus,
    options: function (d) { options = d.values; format.shadow = d.shadow; callFor = d.callFor; },
    sent: function () { close(); $("toast").hidden = true; },
    quiet: function () { $("toast").hidden = true; },
    gifs: function (d) { if (fillGifs) fillGifs(d.list); },
    confirm: function (d) {
      open("Send it?");
      over.append(el("div", "", d.text), el("br"), button("Send", true, function () { ts3jbridge.send("send"); close(); }));
    },
    toast: function (d) {
      $("toast").textContent = d.text;
      $("toast").hidden = false;
      clearTimeout(toastTimer);
      toastTimer = setTimeout(function () { $("toast").hidden = true; }, 5000);
    }
  };
  ts3jbridge.onMessage = function (text) { var d = JSON.parse(text); handlers[d.do](d); };
  ts3jbridge.send("start");
})();
