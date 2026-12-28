/* Theme is a non-sensitive preference, saved only in this browser. */
(function () {
  "use strict";
  var key = "dropbridge-theme";
  var root = document.documentElement;
  function readTheme() {
    try { return localStorage.getItem(key) === "dark" ? "dark" : "light"; }
    catch (_) { return "light"; }
  }
  function setTheme(theme, persist) {
    var dark = theme === "dark";
    root.dataset.theme = dark ? "dark" : "light";
    if (persist) {
      try { localStorage.setItem(key, root.dataset.theme); } catch (_) {}
    }
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.content = dark ? "#151a17" : "#f6f7f4";
    var button = document.getElementById("theme-toggle");
    if (!button) return;
    var next = dark ? "light" : "dark";
    button.setAttribute("aria-pressed", String(dark));
    button.setAttribute("aria-label", "Switch to " + next + " theme");
    button.title = "Switch to " + next + " theme";
    document.getElementById("theme-label").textContent = dark ? "Light" : "Dark";
  }
  setTheme(readTheme(), false);
  document.addEventListener("DOMContentLoaded", function () {
    setTheme(root.dataset.theme, false);
    document.getElementById("theme-toggle").addEventListener("click", function () {
      setTheme(root.dataset.theme === "dark" ? "light" : "dark", true);
    });
  });
  window.addEventListener("storage", function (event) {
    if (event.key === key) setTheme(readTheme(), false);
  });
}());
