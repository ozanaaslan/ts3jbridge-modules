"use strict";
// Drawn with lines in the colour of the text, 17 by 17.
var ICONS = {
  call: "M4.6 2.8 6.4 3l.9 2.9-1.4 1.2a8 8 0 0 0 4 4l1.2-1.4 2.9.9.2 1.8a1.6 1.6 0 0 1-1.7 1.8A10 10 0 0 1 2.8 4.5a1.6 1.6 0 0 1 1.8-1.7z",
  attach: "M14 7.5 8.2 13.3a2.6 2.6 0 0 1-3.7-3.7l6-6a1.8 1.8 0 0 1 2.6 2.6l-5.8 5.8",
  emoji: "M14.5 8.5a6 6 0 1 1-12 0 6 6 0 0 1 12 0M6 10.3c1.2 1.7 3.8 1.7 5 0M6.4 6.8v.4M10.6 6.8v.4",
  gif: "M2.2 4.2h12.6v8.6H2.2zM7 7.3a1.5 1.5 0 1 0 0 2.4V8.6H6.2M9 6.9v3.2M11 10.1V6.9h1.8M11 8.5h1.5",
  code: "M5.5 5 2 8.5 5.5 12M11.5 5 15 8.5 11.5 12",
  settings: "M2.5 5h6M11.5 5h3M2.5 12h3M8.5 12h6M11.5 5a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0M8.5 12a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0",
  open: "M3.8 7.5h9.4v6.3H3.8zM5.8 7.5V5.4a2.7 2.7 0 0 1 5.4 0v2.1",
  save: "M8.5 2.8v8M5.2 7.8l3.3 3.3 3.3-3.3M3 14h11",
  copy: "M6 6h8v8H6zM11 6V3H3v8h3",
  file: "M4 2.5h6l3.5 3.5v8.5H4zM10 2.5V6h3.5",
  reveal: "M2.2 13.2V4h4.3l1.5 1.8h6.8v7.4z",
  pause: "M6 4v9M11 4v9",
  resume: "M5.5 3.5v10l8-5z",
  cancel: "m4.5 4.5 8 8M12.5 4.5l-8 8"
};
function icon(name, size) {
  var ns = "http://www.w3.org/2000/svg", s = document.createElementNS(ns, "svg"), p = document.createElementNS(ns, "path");
  s.setAttribute("viewBox", "0 0 17 17");
  s.setAttribute("width", size || 17);
  s.setAttribute("height", size || 17);
  s.setAttribute("class", "icon");
  p.setAttribute("d", ICONS[name]);
  s.append(p);
  return s;
}
