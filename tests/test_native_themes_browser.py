"""Six Windows themes through the actual loopback native proxy.

Chromium represents the private Windows WebView2 document. Fresh browser
contexts and restarted proxy instances verify native preference persistence.
Everything uses a local test server and fake clipboard, without public traffic.
"""
import asyncio
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request

from playwright.sync_api import sync_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from desktop.clipboard import Clipboard
from desktop.external_share import PendingShares
from desktop.preferences import Preferences
from desktop.proxy import create_app, bind
from test_desktop import MemoryClipboard

PORT = 18988
UPSTREAM = f"http://127.0.0.1:{PORT}"
THEMES = dict(light=("Toss", "#fff7d6"), dark=("Dark", "#191622"),
              indigo=("Indigo", "#e8eaff"), mint=("Mint", "#e6faf0"),
              sunset=("Sunset", "#ffe9dc"), mono=("Mono", "#f4f4f4"))


class Proxy:
    def __init__(self, directory):
        self.directory = directory
        self.queue = PendingShares()
        self.clip = MemoryClipboard()
        self.loop = asyncio.new_event_loop()
        self.ready = threading.Event()
        self.error = None
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()
        assert self.ready.wait(10)
        if self.error:
            raise self.error

    def _run(self):
        asyncio.set_event_loop(self.loop)
        try:
            self.runner, self.url = self.loop.run_until_complete(bind(create_app(
                Clipboard(self.clip), upstream=UPSTREAM, preferences=Preferences(self.directory),
                external_shares=self.queue)))
            self.ready.set()
            self.loop.run_forever()
        except BaseException as exc:
            self.error = exc
            self.ready.set()
        finally:
            if hasattr(self, "runner"):
                self.loop.run_until_complete(self.runner.cleanup())
            self.loop.close()

    def close(self):
        self.loop.call_soon_threadsafe(self.loop.stop)
        self.thread.join(10)
        self.queue.close()


def page(browser, url, stale_theme=None):
    ctx = browser.new_context(viewport={"width": 1366, "height": 900})
    ctx.add_init_script("Object.defineProperty(window,'RTCPeerConnection',{value:undefined})")
    if stale_theme:
        ctx.add_init_script(f"try{{localStorage.setItem('dropbridge-theme',{json.dumps(stale_theme)})}}catch{{}}")
    p = ctx.new_page()
    p.goto(url)
    expect(p.locator("#settings-open")).to_be_visible()
    return ctx, p


def check(p, theme):
    name, bg = THEMES[theme]
    expect(p.locator("html")).to_have_attribute("data-theme", theme)
    expect(p.locator("#native-theme-select")).to_have_value(theme)
    expect(p.locator("#theme-picker")).to_have_value(theme)
    assert p.locator('meta[name="theme-color"]').get_attribute("content") == bg
    assert p.evaluate("getComputedStyle(document.documentElement).getPropertyValue('--background').trim()") == bg
    assert p.locator("#native-theme-select option").all_text_contents() == [v[0] for v in THEMES.values()]
    assert p.locator("#theme-picker option").all_text_contents() == [v[0] for v in THEMES.values()]
    assert p.locator("#theme-label").inner_text().strip() == ("Toss" if theme == "dark" else "Dark")


def wait_saved(p, directory, theme):
    for _ in range(75):
        if Preferences(directory).theme == theme:
            return
        p.wait_for_timeout(40)
    raise AssertionError(f"Native theme was not saved: {theme}")


def settings(p):
    p.locator("#settings-open").click()
    expect(p.locator("#toss-appearance")).to_be_visible()


def screenshot(p, name):
    out = os.environ.get("DROPBRIDGE_THEME_SCREENSHOTS")
    if out:
        directory = Path(out)
        directory.mkdir(parents=True, exist_ok=True)
        p.screenshot(path=str(directory / name), full_page=False)


def run():
    process = subprocess.Popen([sys.executable, "server.py"], cwd=ROOT,
        env=dict(os.environ, PORT=str(PORT), STUN_URL=""),
        stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
    proxy = None
    try:
        for _ in range(100):
            try:
                urllib.request.urlopen(UPSTREAM+"/health", timeout=.5)
                break
            except Exception:
                time.sleep(.1)
        else:
            raise RuntimeError("Local test upstream unavailable")
        with tempfile.TemporaryDirectory() as tmp, sync_playwright() as pw:
            directory = Path(tmp)
            pref = Preferences(directory)
            assert pref.theme == "light"
            pref.set_name("Windows test device")
            pref.set_pair_preferences({"autoApprove":False, "remember":False})
            pref.set_workspace_preferences({"autoFiles":False, "autoSend":True})
            unchanged = (pref.name, pref.pair_preferences(), pref.workspace_preferences())
            browser = pw.chromium.launch(executable_path=os.environ.get("DROPBRIDGE_CHROMIUM") or None,
                headless=True,args=["--no-sandbox","--disable-dev-shm-usage"])
            expected = "light"
            # Alternate both existing native/Settings appearance controls.
            for i, theme in enumerate(THEMES):
                proxy = Proxy(directory)
                ctx,p = page(browser, proxy.url, "dark" if expected != "dark" else "light")
                check(p, expected)
                if i % 2 == 0:
                    p.locator("#native-identity > summary").click()
                    p.locator("#native-theme-select").select_option(theme)
                    check(p,theme)
                    p.locator("#native-identity > summary").click()
                    settings(p)
                    check(p,theme)
                else:
                    settings(p)
                    p.locator("#theme-picker").select_option(theme)
                    check(p,theme)
                wait_saved(p,directory,theme)
                screenshot(p,f"settings-{theme}.png")
                p.locator("#settings-close").click()
                screenshot(p,f"home-{theme}.png")
                p.reload()
                check(p,theme)
                loaded = Preferences(directory)
                assert (loaded.name, loaded.pair_preferences(), loaded.workspace_preferences()) == unchanged
                ctx.close()
                proxy.close(); proxy = None
                expected = theme
                print(f"{THEMES[theme][0]}: native selectors synchronized, persisted after reload; next fresh proxy reads disk: PASS", flush=True)
            proxy = Proxy(directory)
            ctx,p = page(browser, proxy.url, "light")
            check(p,"mono")
            # Rapid changes use the existing ordered theme-set fetch chain.
            settings(p)
            for theme in ("dark", "mint", "sunset", "indigo"):
                p.locator("#theme-picker").select_option(theme)
            wait_saved(p,directory,"indigo")
            check(p,"indigo")
            p.locator("#settings-close").click()
            p.locator("#theme-toggle").click()
            wait_saved(p,directory,"dark")
            check(p,"dark")
            p.locator("#theme-toggle").click()
            wait_saved(p,directory,"light")
            check(p,"light")
            # The existing native API still requires authentication and rejects unsupported themes.
            statuses = p.evaluate("""async()=>{const post=(data,token)=>fetch('/native/clipboard',{method:'POST',headers:{'Content-Type':'application/json','X-DropBridge-Native':token},body:JSON.stringify(data)}).then(r=>r.status);const key=document.querySelector('meta[name="dropbridge-native-token"]').content;return [await post({action:'theme-set',theme:'mint'},'wrong'),await post({action:'theme-set',theme:'<bad>'},key)]}""")
            assert statuses == [403,400], statuses
            assert Preferences(directory).theme == "light"
            print("Native restart authority over stale browser storage, rapid ordered changes, quick Toss/Dark switch, authenticated API and invalid-value rejection: PASS",flush=True)
            p.locator("#create").click()
            expect(p.locator("#room")).to_be_visible()
            expect(p.locator("#qr img")).to_be_visible()
            p.locator("#nav-send").click()
            p.locator("#text").fill("Keep this draft while changing the appearance.")
            qr = p.locator("#qr img").get_attribute("src")
            mode = p.locator("#workspace-mode").input_value()
            for theme in THEMES:
                settings(p)
                assert p.locator("#native-send").is_visible()
                p.locator("#theme-picker").select_option(theme)
                check(p,theme)
                wait_saved(p,directory,theme)
                p.locator("#settings-close").click()
                expect(p.locator("#room")).to_be_visible()
                expect(p.locator("#send-panel")).to_be_visible()
                expect(p.locator("#devices-panel")).to_be_visible()
                expect(p.locator("#transfers-panel")).to_be_visible()
                assert p.locator("#workspace-mode").input_value() == mode
                assert p.locator("#text").input_value() == "Keep this draft while changing the appearance."
                assert p.locator("#qr img").get_attribute("src") == qr
                assert p.locator("#qr").evaluate("e=>getComputedStyle(e).backgroundColor") == "rgb(255, 255, 255)"
                screenshot(p,f"room-{theme}.png")
            p.locator("#nav-home").click()
            expect(p.locator("#room")).to_be_visible()
            expect(p.locator("#send-panel")).to_be_hidden()
            expect(p.locator("#transfers-panel")).to_be_hidden()
            p.locator("#nav-send").click()
            expect(p.locator("#send-panel")).to_be_visible()
            assert p.locator("#text").input_value() == "Keep this draft while changing the appearance."
            assert p.locator("#qr img").get_attribute("src") == qr
            p.locator("#leave").click()
            ctx.close()
            proxy.close(); proxy = None
            # Non-native browsers continue to save in their original localStorage key.
            ctx,p = page(browser, UPSTREAM)
            assert p.locator("#native-identity").is_hidden()
            settings(p)
            p.locator("#theme-picker").select_option("mint")
            p.locator("#settings-close").click()
            p.reload()
            expect(p.locator("html")).to_have_attribute("data-theme","mint")
            assert p.evaluate("localStorage.getItem('dropbridge-theme')") == "mint"
            ctx.close()
            browser.close()
            print("Six native room palettes, QR white/unchanged, clipboard controls, preserved draft/mode, status-only Home, wide panels restored, unaffected web localStorage: PASS",flush=True)
    finally:
        if proxy:
            proxy.close()
        process.terminate()
        process.wait(timeout=10)


if __name__ == "__main__":
    run()
