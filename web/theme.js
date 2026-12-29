/* Theme is a non-sensitive preference, saved only in this browser. */
(function () {
  "use strict";
  var key = "dropbridge-theme";
  var root = document.documentElement;
  var nativeToken = document.querySelector('meta[name="dropbridge-native-token"]')?.content;
  var nativeTheme = document.querySelector('meta[name="dropbridge-native-theme"]')?.content;
  var pending = Promise.resolve();
  if(nativeToken) root.dataset.native = "true";
  function readTheme() {
    if(nativeTheme === "dark" || nativeTheme === "light") return nativeTheme;

    try { return localStorage.getItem(key) === "dark" ? "dark" : "light"; }
    catch (_) { return "light"; }
  }
  function setTheme(theme, persist) {
    var dark = theme === "dark";
    root.dataset.theme = dark ? "dark" : "light";
    if (persist) {
      try { localStorage.setItem(key, root.dataset.theme); } catch (_) {}
      if(nativeTheme && nativeToken){
        nativeTheme=root.dataset.theme;
        var selected=nativeTheme;
        pending=pending.catch(()=>{}).then(()=>fetch('/native/clipboard',{
          method:'POST',headers:{'Content-Type':'application/json','X-DropBridge-Native':nativeToken},
          body:JSON.stringify({action:'theme-set',theme:selected})
        })).then(r=>{if(!r.ok)throw Error('Theme preference could not be saved')}).catch(()=>{});
      }
    }
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.content = dark ? "#151a17" : "#f6f7f4";
    var picker=document.getElementById("native-theme-select");
    if(picker)picker.value=root.dataset.theme;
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
    var picker=document.getElementById("native-theme-select");
    if(picker){picker.addEventListener("change",function(){setTheme(picker.value,true)});}
    document.getElementById("theme-toggle").addEventListener("click", function () {
      setTheme(root.dataset.theme === "dark" ? "light" : "dark", true);
    });
  });
  window.addEventListener("storage", function (event) {
    if (event.key === key) setTheme(readTheme(), false);
  });
}());
