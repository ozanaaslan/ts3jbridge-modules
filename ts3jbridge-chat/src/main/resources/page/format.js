"use strict";
// Turns a message into elements. Everything here comes from strangers: text only ever becomes text, and of HTML
// only known elements are built anew.
var format = (function () {
  var MOST = 20000, NODES = 3000;
  var INLINE = /`([^`\n]+)`|\[url\]([^\[\]]+)\[\/url\]|\[url=([^\[\]]+)\]([^\[\]]+)\[\/url\]|\[(b|i|u|s)\]([\s\S]+?)\[\/\5\]|\[color=(#?\w{1,20})\]([\s\S]+?)\[\/color\]|\*\*([^\n]+?)\*\*|~~([^\n]+?)~~|((?:https?|shadow):\/\/[^\s<>\[\]"]+)|:([a-z0-9_]{1,24}):/i;
  var TAGS = "a abbr b blockquote br caption center code dd del details div dl dt em h1 h2 h3 h4 h5 h6 hr i ins kbd li mark ol p pre q s samp small span strong sub summary sup table tbody td tfoot th thead tr u ul".split(" ");
  var STYLES = ["color", "background-color", "text-align", "font-weight", "font-style", "text-decoration", "border", "padding", "border-radius", "font-size"];
  var WORDS = new Set(("abstract and as assert async await begin bool boolean break byte case catch char class const constexpr continue def default defer del delete do double elif else end enum except export extends extern false final finally float fn for foreach from func function global go goto if impl implements import in include inline instanceof int interface internal is lambda let long match mod module mut namespace native new nil none nonlocal not null nullptr object of operator or override package pass private protected pub public raise readonly record ref return sealed select self short signed sizeof static string struct super switch synchronized template then this throw throws trait transient true try type typedef typename typeof union unsafe unsigned use using val var virtual void volatile when where while with yield " +
    "SELECT FROM WHERE INSERT INTO UPDATE DELETE CREATE TABLE JOIN ON AND OR NOT NULL ORDER BY GROUP LIMIT VALUES SET True False None").split(" "));

  function el(name, cls, text) {
    var e = document.createElement(name);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }

  var from = null; // the message that is being made

  function link(url, text) {
    if (from && format.shadow && /^shadow:\/\/[^\s]+$/i.test(url)) {
      var id = from.id, s = el("a", "", text);
      s.href = "#";
      s.title = url;
      s.onclick = function (e) { e.preventDefault(); ts3jbridge.send("shadow\n" + id + "\n" + url); };
      return s;
    }
    if (!/^https?:\/\/[^\s]+$/i.test(url)) return document.createTextNode(text === url ? url : text + " (" + url + ")");
    var a = el("a", "", text);
    a.href = "#";
    a.title = url; // the text can say anything
    a.onclick = function (e) { e.preventDefault(); ts3jbridge.send("link\n" + url); };
    return a;
  }

  function smileys(text, out) {
    text.split(/(\s+)/).forEach(function (w) { out.append(Object.prototype.hasOwnProperty.call(SMILEYS, w) ? SMILEYS[w] : w); });
  }

  function inline(text, out, depth) {
    while (text) {
      var m = depth < 6 && INLINE.exec(text);
      if (!m) { smileys(text, out); return; }
      smileys(text.slice(0, m.index), out);
      var e = null, inner = null;
      if (m[1] !== undefined) out.append(el("code", "", m[1]));
      else if (m[2] !== undefined) out.append(link(m[2], m[2]));
      else if (m[3] !== undefined) out.append(link(m[3], m[4]));
      else if (m[5]) { e = el(m[5].toLowerCase()); inner = m[6]; }
      else if (m[7]) { e = el("span"); e.style.color = m[7]; inner = m[8]; }
      else if (m[9]) { e = el("b"); inner = m[9]; }
      else if (m[10]) { e = el("s"); inner = m[10]; }
      else if (m[11]) {
        var url = m[11].replace(/[.,;:!?)'*]+$/, "");
        out.append(link(url, url));
        text = text.slice(m.index + url.length);
        continue;
      }
      else out.append(Object.prototype.hasOwnProperty.call(EMOJI_BY_NAME, m[12]) ? EMOJI_BY_NAME[m[12]] : m[0]);
      if (e) { inline(inner, e, depth + 1); out.append(e); }
      text = text.slice(m.index + m[0].length);
    }
  }

  function colours(code, pre, lang) {
    if (code.length > 50000) { pre.textContent = code; return; }
    var hash = /^(py|python|sh|bash|yaml|yml|rb|ruby|toml|ini|ps1|powershell|r|perl)$/i.test(lang), sql = /sql|lua/i.test(lang);
    var parts = new RegExp("(\\/\\*[\\s\\S]*?(?:\\*\\/|$)|\\/\\/[^\\n]*" + (hash ? "|#[^\\n]*" : "") + (sql ? "|--[^\\n]*" : "") + ")|(\"(?:\\\\.|[^\"\\\\\\n])*\"?|'(?:\\\\.|[^'\\\\\\n])*'?)|(\\b\\d[\\w.]*)|([A-Za-z_]\\w*)", "g");
    var at = 0, m;
    while ((m = parts.exec(code))) {
      var cls = m[1] ? "c" : m[2] ? "s" : m[3] ? "n" : WORDS.has(m[4]) ? "k" : "";
      if (!cls) continue;
      pre.append(code.slice(at, m.index), el("span", cls, m[0]));
      at = m.index + m[0].length;
    }
    pre.append(code.slice(at));
  }

  function block(lang, code) {
    var box = el("div", "code"), top = el("div"), pre = el("pre"), copy = el("button", "tool");
    copy.title = "Copy";
    copy.append(icon("copy", 15));
    top.append(el("span", "", lang || "code"), copy);
    copy.onclick = function () { ts3jbridge.send("copy\n" + code); };
    colours(code, pre, lang);
    box.append(top, pre);
    if (/^(html|svg)$/i.test(lang) && code.length <= MOST) {
      var page = null, show = el("button", "link", "Show as page");
      show.onclick = function () {
        if (!page) { page = html(code); box.append(page); pre.hidden = true; } else { page.remove(); page = null; pre.hidden = false; }
        show.textContent = page ? "Show code" : "Show as page";
      };
      top.insertBefore(show, copy);
    }
    return box;
  }

  function html(text) {
    var out = el("div", "html"), left = NODES;
    function copy(from, to, depth) {
      from.childNodes.forEach(function (n) {
        if (left-- <= 0 || depth > 30) return;
        if (n.nodeType === 3) { to.append(n.data); return; }
        if (n.nodeType !== 1) return;
        var name = n.localName;
        if (/^(script|style|template|iframe|object|title|noscript|svg|math)$/.test(name)) return;
        var e = to;
        if (TAGS.indexOf(name) >= 0) {
          e = name === "a" ? link(n.getAttribute("href") || "", "") : el(name);
          if (e.nodeType === 3) e = el("span");
          ["colspan", "rowspan"].forEach(function (a) { if (/^\d{1,2}$/.test(n.getAttribute(a) || "")) e.setAttribute(a, n.getAttribute(a)); });
          STYLES.forEach(function (s) {
            var v = n.style ? n.style.getPropertyValue(s) : "";
            if (v && v.length < 80 && !/url|var|image|expression/i.test(v) && !(s === "font-size" && !/^([1-4]?\d(\.\d+)?px|[0-2](\.\d+)?r?em|\d{2,3}%|[a-z-]+)$/.test(v))) e.style.setProperty(s, v);
          });
          to.append(e);
        }
        copy(n, e, depth + 1);
      });
    }
    copy(new DOMParser().parseFromString(text, "text/html").body, out, 0); // such a document runs and loads nothing
    return out;
  }

  function message(text, m) {
    from = m || null;
    var out = el("div", "text");
    if (text.length > MOST) { out.textContent = text; return out; }
    if (/^\s*<([a-z][a-z0-9]*)[\s>]/i.test(text) && /<\/[a-z][a-z0-9]*>\s*$/i.test(text)) return html(text);
    var parts = text.split(/```([\w+#.-]*)[ \t]*\n?([\s\S]*?)```/);
    for (var i = 0; i < parts.length; i += 3) {
      var plain = parts[i];
      if (i > 0) plain = plain.replace(/^\n/, "");
      if (i + 1 < parts.length) plain = plain.replace(/\n$/, "");
      inline(plain, out, 0);
      if (i + 1 < parts.length) out.append(block(parts[i + 1], parts[i + 2].replace(/\n$/, "")));
    }
    if (parts.length === 1 && out.textContent.length <= 24 && !/[\w<>()?!.,]/.test(out.textContent) && /[\u2600-\u27bf\ud83c-\ud83e]/.test(out.textContent)) out.classList.add("big");
    return out;
  }

  return { message: message, el: el, shadow: false };
})();
