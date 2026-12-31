/* Responsive room navigation; transport and room state live in app.js. */
(() => {
  'use strict';
  const byId = id => document.getElementById(id);
  const room = byId('room');
  const grid = byId('room-grid');
  const nav = byId('room-nav');
  const desktop = matchMedia('(min-width:800px)');
  const wide = matchMedia('(min-width:1150px)');
  const shellNav = byId('toss-shell-nav');
  const views = ['home','send','chat','transfers','devices'];
  const tabs = Object.fromEntries(views.map(view => [view, byId('tab-' + view)]));
  const shellTabs = Object.fromEntries(views.map(view => [view, byId('nav-' + view)]));
  const panels = {devices:byId('devices-panel'),send:byId('send-panel'),transfers:byId('transfers-panel')};
  let current = 'send';
  let lastLeft = 'send';
  let activeDestination = 'send';
  let unread = 0;
  let previousRequests = 0;
  let joined = false;
  const header = document.querySelector('.header-inner');
  const roomActions = document.querySelector('.room-actions');
  const themeButton = byId('theme-toggle');
  const modePicker = byId('workspace-mode');
  const settingsButton = byId('settings-open');
  const inboxButton = byId('inbox-jump');
  const statusLabel = header.querySelector('.status');
  function placeRoomActions(inRoom) {
    if(inRoom) {
      roomActions.prepend(modePicker,settingsButton,themeButton,inboxButton);
      byId('room-state-slot').append(statusLabel);
    } else {
      header.append(statusLabel,modePicker,settingsButton,inboxButton,themeButton);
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
    // Keep the original room-nav breakpoint/visibility contract; the
    // presentation-only shell nav carries the same destinations outside it.
    nav.hidden = room.hidden || wide.matches;
    shellNav.hidden = !room.hidden && !wide.matches;
    nav.setAttribute('aria-orientation', desktop.matches ? 'vertical' : 'horizontal');
    for (const view of ['send','chat','transfers']) shellTabs[view].disabled = room.hidden;
    shellTabs.devices.setAttribute('aria-controls', room.hidden ? 'settings-dialog' : 'devices-panel');
    if (room.hidden) shellTabs.devices.setAttribute('aria-haspopup','dialog');
    else shellTabs.devices.removeAttribute('aria-haspopup');
    if (wide.matches) grid.removeAttribute('data-view');
    else {
      if (desktop.matches && current === 'transfers') current = lastLeft;
      grid.dataset.view = current;
    }
    // An explicit Home is the approved status-only exception at every width.
    // It never resets, leaves or changes the mode of the joined room.
    grid.toggleAttribute('data-toss-home', !room.hidden && current === 'home');
    for (const view of views) {
      const active = activeDestination === view;
      tabs[view].setAttribute('aria-selected', String(active));
      tabs[view].tabIndex = active ? 0 : -1;
      if ((room.hidden && view === 'home') || (!room.hidden && active))
        shellTabs[view].setAttribute('aria-current','page');
      else shellTabs[view].removeAttribute('aria-current');
      if (!panels[view]) continue;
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
    if (room.hidden) {
      if (view === 'home') window.scrollTo({top:0,behavior:'instant'});
      else if (view === 'devices') byId('settings-open').click();
      return;
    }
    if (view === 'chat') {
      // Use the existing modal/mode action, not a second chat state.
      byId('chat-open').click();
      return;
    }
    if (view === 'transfers') {
      unread = 0;
      badgeTransfers();
      if (desktop.matches) {
        // The inbox normally remains alongside the selected left panel.
        // On Home only a deliberate navigation restores that dashboard.
        if (move) {
          if (current === 'home') current = lastLeft;
          activeDestination = 'transfers';
          refreshNavigation();
          panels.transfers.scrollIntoView({block:'nearest',inline:'nearest',behavior:'instant'});
        }
        return;
      }
    } else if (view !== 'home') lastLeft = view;
    current = activeDestination = view;
    refreshNavigation();
    if (move && (!desktop.matches || view === 'home')) window.scrollTo({top:0,behavior:'instant'});
    else if (move && panels[view]) panels[view].scrollIntoView({block:'nearest',inline:'nearest',behavior:'instant'});
  }

  function syncRoom() {
    if (room.hidden) {
      placeRoomActions(false);
      joined = false;
      unread = previousRequests = 0;
      current = lastLeft = activeDestination = 'send';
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

  for (const view of views) {
    tabs[view].addEventListener('click', () => go(view,true));
    shellTabs[view].addEventListener('click', () => go(view,true));
  }
  nav.addEventListener('keydown', event => {
    let i = views.indexOf(activeDestination);
    switch(event.key){
      case 'ArrowLeft': case 'ArrowUp': i = (i + views.length - 1) % views.length; break;
      case 'ArrowRight': case 'ArrowDown': i = (i + 1) % views.length; break;
      case 'Home': i = 0; break;
      case 'End': i = views.length - 1; break;
      default: return;
    }
    event.preventDefault();
    go(views[i],true);
    if (views[i] !== 'chat') tabs[views[i]].focus();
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
    else if (activeDestination === 'transfers') current = 'transfers';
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
