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
