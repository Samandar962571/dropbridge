"""Browser helpers for the collapsed join UI (Playwright)."""
def open_join(page):
    details=page.locator(".join-options")
    if details.count() and details.get_attribute("open") is None:
        details.locator("summary").click()

def join_room(page):
    banner=page.locator("#invite-banner")
    if banner.count() and banner.is_visible():
        page.locator("#invite-join").click()
    else:
        open_join(page)
        page.locator("#join").click()

def mock_save_dialog(context):
    """Emulate the user's browser save dialog, preserving exact output bytes.

    Headless Chromium cannot show the OS save picker. Native picker and
    streaming endpoints are covered by separate proxy tests.
    """
    context.add_init_script("""(() => {
      Object.defineProperty(window,'showSaveFilePicker',{configurable:true,value:async({suggestedName})=>{
        let parts=[],closed=false;
        return {createWritable:async()=>({
          async write(bytes){if(closed)throw Error('closed');parts.push(new Uint8Array(bytes).slice())},
          async close(){if(closed)return;closed=true;const url=URL.createObjectURL(new Blob(parts));
            const a=document.createElement('a');a.href=url;a.download=suggestedName;
            document.body.append(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(url),60000)},
          async abort(){closed=true;parts=[]}
        })};
      }});
    })()""")
