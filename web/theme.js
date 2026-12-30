/* Theme is a non-sensitive appearance preference. Native Windows uses its
   existing authenticated preferences API; browsers keep their local theme. */
(function () {
  "use strict";
  var key = "dropbridge-theme";
  var root = document.documentElement;
  var nativeToken = document.querySelector('meta[name="dropbridge-native-token"]')?.content;
  var nativeTheme = document.querySelector('meta[name="dropbridge-native-theme"]')?.content;
  var pending = Promise.resolve();
  var themes = ["light", "dark", "indigo", "mint", "sunset", "mono"];
  var backgrounds = {light:"#fff7d6",dark:"#191622",indigo:"#e8eaff",mint:"#e6faf0",sunset:"#ffe9dc",mono:"#f4f4f4"};
  function validTheme(value) { return themes.indexOf(value) !== -1; }
  if(nativeToken) root.dataset.native = "true";
  function readTheme() {
    if(nativeToken) return validTheme(nativeTheme) ? nativeTheme : "light";

    try { var saved=localStorage.getItem(key); return validTheme(saved) ? saved : "light"; }
    catch (_) { return "light"; }
  }
  function setTheme(theme, persist) {
    theme = validTheme(theme) ? theme : "light";
    var dark = theme === "dark";
    root.dataset.theme = theme;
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
    if (meta) meta.content = backgrounds[theme];
    var picker=document.getElementById("native-theme-select");
    if(picker)picker.value=root.dataset.theme;
    var themePicker=document.getElementById("theme-picker");
    if(themePicker)themePicker.value=theme;
    var button = document.getElementById("theme-toggle");
    if (!button) return;
    var next = dark ? "Toss" : "dark";
    button.setAttribute("aria-pressed", String(dark));
    button.setAttribute("aria-label", "Switch to " + next + " theme");
    button.title = "Switch to " + next + " theme";
    document.getElementById("theme-label").textContent = dark ? "Toss" : "Dark";
  }
  setTheme(readTheme(), false);
  document.addEventListener("DOMContentLoaded", function () {
    setTheme(root.dataset.theme, false);
    var picker=document.getElementById("native-theme-select");
    if(picker){picker.addEventListener("change",function(){setTheme(picker.value,true)});}
    var themePicker=document.getElementById("theme-picker");
    if(themePicker)themePicker.addEventListener("change",function(){setTheme(themePicker.value,true)});
    document.getElementById("theme-toggle").addEventListener("click", function () {
      setTheme(root.dataset.theme === "dark" ? "light" : "dark", true);
    });
  });
  window.addEventListener("storage", function (event) {
    if (event.key === key) setTheme(readTheme(), false);
  });
}());
