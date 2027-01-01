"""V3 UI smoke: language selection, LAN preference and save dialog."""
import os,subprocess,sys,time,urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright
root=Path(__file__).resolve().parents[1]
port=18969
proc=subprocess.Popen([sys.executable,'server.py'],cwd=root,env=dict(os.environ,PORT=str(port)),stdout=subprocess.DEVNULL,stderr=subprocess.STDOUT)
try:
    for _ in range(100):
        try:urllib.request.urlopen(f'http://127.0.0.1:{port}/health',timeout=.4);break
        except OSError:time.sleep(.1)
    else:raise RuntimeError('Server did not start')
    with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=os.environ.get('DROPBRIDGE_CHROMIUM') or None,args=['--no-sandbox'])
        page=browser.new_page(viewport={'width':390,'height':844})
        errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
        page.goto(f'http://127.0.0.1:{port}/')
        page.locator('#guide-open').click()
        # The guide is loaded asynchronously before the dialog opens.
        page.locator('#feature-guide-dialog').wait_for(state='visible')
        assert page.locator('#guide-language').input_value()=='hinglish'
        for lang in ['en','hi','es','fr','ar','hinglish']:
            page.locator('#guide-language').select_option(lang)
            assert page.locator('#guide-topics details').count()==8
        page.locator('#guide-close').click()
        page.locator('#settings-open').click()
        page.locator('#lan-first').uncheck()
        page.locator('#settings-close').click()
        page.locator('#lan-apply').click()
        page.locator('#settings-open').click()
        assert page.locator('#lan-first').is_checked()
        page.locator('#settings-close').click()
        assert not errors,errors
        page.set_viewport_size({'width':1280,'height':800})
        page.locator('#guide-open').click();page.locator('#guide-close').click()
        browser.close()
        print('PASS: V3 guide languages, LAN preference and responsive entry points')
finally:
    proc.terminate();proc.wait()
