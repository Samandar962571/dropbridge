/* Responsive room navigation; transport and room state live in app.js. */
(() => {
  'use strict';
  const byId = id => document.getElementById(id);
  const room = byId('room');
  const grid = byId('room-grid');
  const nav = byId('room-nav');
  const desktop = matchMedia('(min-width:800px)');
  const wide = matchMedia('(min-width:1150px)');
  const views = ['devices','send','transfers'];
  const tabs = Object.fromEntries(views.map(view => [view, byId('tab-' + view)]));
  const panels = {devices:byId('devices-panel'),send:byId('send-panel'),transfers:byId('transfers-panel')};
  let current = 'send';
  let lastLeft = 'send';
  let unread = 0;
  let previousRequests = 0;
  let joined = false;
  const header = document.querySelector('.header-inner');
  const roomActions = document.querySelector('.room-actions');
  const themeButton = byId('theme-toggle');
  const inboxButton = byId('inbox-jump');
  const statusLabel = header.querySelector('.status');
  function placeRoomActions(inRoom) {
    if(inRoom) {
      roomActions.prepend(themeButton,inboxButton);
      byId('room-state-slot').append(statusLabel);
    } else {
      header.append(statusLabel,inboxButton,themeButton);
    }
  }

  function badge(el, count) {
    el.hidden = count === 0;
    el.textContent = count > 99 ? '99+' : String(count);
  }

  function badgeTransfers() {
    badge(byId('transfers-count'), unread);
    badge(byId('inbox-count'), unread);
    tabs.transfers.setAttribute('aria-label','Transfers' + (unread ? ', ' + unread + ' new' : ''));
    byId('inbox-jump').setAttribute('aria-label','Open transfers inbox' + (unread ? ', ' + unread + ' new' : ''));
  }

  function refreshNavigation() {
    nav.hidden = room.hidden || wide.matches;
    if (wide.matches) grid.removeAttribute('data-view');
    else {
      if (desktop.matches && current === 'transfers') current = lastLeft;
      grid.dataset.view = current;
    }
    for (const view of views) {
      const active = current === view;
      tabs[view].setAttribute('aria-selected', String(active));
      tabs[view].tabIndex = active ? 0 : -1;
      if (wide.matches || (desktop.matches && view === 'transfers')) {
        panels[view].removeAttribute('role');
        panels[view].removeAttribute('aria-labelledby');
      } else {
        panels[view].setAttribute('role','tabpanel');
        panels[view].setAttribute('aria-labelledby','tab-' + view);
      }
    }
  }

  function go(view, move = false) {
    if (!views.includes(view)) return;
    if (view === 'transfers') {
      unread = 0;
      badgeTransfers();
      if (desktop.matches) return; // Sidebar is already visible.
    } else lastLeft = view;
    current = view;
    refreshNavigation();
    if (move && !desktop.matches) window.scrollTo({top:0,behavior:'instant'});
  }

  function syncRoom() {
    if (room.hidden) {
      placeRoomActions(false);
      joined = false;
      unread = previousRequests = 0;
      current = lastLeft = 'send';
      badgeTransfers();
      badge(byId('devices-count'),0);
      tabs.devices.setAttribute('aria-label','Devices');
      refreshNavigation();
      return;
    }
    if (!joined) {
      placeRoomActions(true);
      joined = true;
      // Host needs the invite, guest can start composing immediately.
      go(byId('invite').hidden ? 'send' : 'devices');
    } else refreshNavigation();
  }

  for (const view of views) tabs[view].addEventListener('click', () => go(view,true));
  nav.addEventListener('keydown', event => {
    const choices = desktop.matches ? views.slice(0,2) : views;
    let i = choices.indexOf(current);
    switch(event.key){
      case 'ArrowLeft': i = (i + choices.length - 1) % choices.length; break;
      case 'ArrowRight': i = (i + 1) % choices.length; break;
      case 'Home': i = 0; break;
      case 'End': i = choices.length - 1; break;
      default: return;
    }
    event.preventDefault();
    go(choices[i],true);
    tabs[choices[i]].focus();
  });
  // Capture phase overrides the prior scroll handler without touching app.js.
  byId('inbox-jump').addEventListener('click', event => {
    if (room.hidden) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    go('transfers',true);
    if (desktop.matches) byId('transfers').scrollTop = 0;
  },true);
  wide.addEventListener('change',refreshNavigation);
  desktop.addEventListener('change', () => {
    if (desktop.matches) { unread = 0; badgeTransfers(); }
    refreshNavigation();
  });

  new MutationObserver(syncRoom).observe(room,{attributes:true,attributeFilter:['hidden']});
  new MutationObserver(() => {
    if (room.hidden) return;
    const count = byId('requests').children.length;
    badge(byId('devices-count'),count);
    tabs.devices.setAttribute('aria-label','Devices' + (count ? ', ' + count + ' requests' : ''));
    // A host on Send needs to approve a new joining device.
    if (count > previousRequests && !wide.matches) go('devices',true);
    previousRequests = count;
  }).observe(byId('requests'),{childList:true});
  new MutationObserver(records => {
    if (room.hidden) return;
    if (!desktop.matches && current !== 'transfers') {
      for (const record of records) unread += [...record.addedNodes].filter(node => node.nodeType === 1).length;
      badgeTransfers();
    }
  }).observe(byId('transfers'),{childList:true});
  window.DropBridgeLayout = Object.freeze({
    show(view) { if (!room.hidden) go(view,!desktop.matches); }
  });
  // The full-screen chat is an independent modal. Keep the underlying
  // transfer workspace intact and out of the keyboard/focus traversal.
  const chat = byId('chat-screen');
  const outsideChat = Array.from(document.querySelectorAll('body > header, body > main, body > footer'));
  let chatWasOpen = false;
  function syncChat() {
    const open = !chat.hidden;
    outsideChat.forEach(node => { node.inert = open; });
    if (open && !chat.contains(document.activeElement)) byId('chat-back').focus({preventScroll:true});
    else if (!open && chatWasOpen && !room.hidden &&
        (chat.contains(document.activeElement) || document.activeElement === document.body)) {
      byId('chat-open').focus({preventScroll:true});
    }
    chatWasOpen = open;
  }
  new MutationObserver(syncChat).observe(chat,{attributes:true,attributeFilter:['hidden']});
  chat.addEventListener('keydown', event => {
    if (event.key === 'Escape') {
      event.preventDefault();
      byId('chat-back').click();
      return;
    }
    if (event.key !== 'Tab') return;
    const items = Array.from(chat.querySelectorAll('button:not(:disabled), input:not(:disabled), textarea:not(:disabled), select:not(:disabled), a[href]'))
      .filter(node => node.getClientRects().length && node.tabIndex >= 0);
    if (!items.length) return;
    const first = items[0], last = items[items.length-1];
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
    else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
  });
  syncChat();
  syncRoom();
})();
