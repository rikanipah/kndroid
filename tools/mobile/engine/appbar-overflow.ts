// 顶栏功能键溢出：放不下时以 ∨ 收纳溢出操作，保留原图标与完整功能名，宽度变化后重算。
const X = (s: string) => s.replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c] as string));

if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
  document.addEventListener('pointerdown', (ev) => {
    if ((ev.target as Element | null)?.closest?.('.abov-menu,.abov')) return;
    document.querySelectorAll<HTMLElement>('.abov-menu').forEach((m) => { m.hidden = true; });
  }, { passive: true });
}

export function fitAppbars(root: ParentNode = document): void {
  root.querySelectorAll<HTMLElement>('.appbar').forEach((bar) => {
    try {
      bar.querySelector('.abov')?.remove();
      bar.querySelector('.abov-menu')?.remove();
      const bs = [...bar.querySelectorAll<HTMLButtonElement>('button.ab-btn')].filter((b) => !b.closest('.zone-switch-sheet,.cb-appbar-search,.appbar-search'));
      bs.forEach((b) => { b.style.display = ''; });
      if (bs.length < 2 || bar.scrollWidth <= bar.clientWidth + 1) return;
      const e = document.createElement('button');
      e.type = 'button';
      e.className = 'ab-btn abov';
      e.textContent = '∨';
      e.title = '更多操作';
      e.setAttribute('aria-label', '更多操作');
      (bar.querySelector('.abbar-right') || bar).append(e);
      const hid: HTMLButtonElement[] = [];
      for (let i = bs.length - 1; i > 0 && bar.scrollWidth > bar.clientWidth + 1; i -= 1) {
        bs[i].style.display = 'none';
        hid.unshift(bs[i]);
      }
      if (!hid.length) { e.remove(); return; }
      const m = document.createElement('div');
      m.className = 'abov-menu';
      m.hidden = true;
      m.innerHTML = hid.map((b, i) => `<button type="button" class="abov-item" data-i="${i}"${b.disabled ? ' disabled' : ''}><span class="abov-ico">${b.innerHTML}</span><span class="abov-label">${X((b.getAttribute('aria-label') || b.title || b.textContent || '更多').trim())}</span></button>`).join('');
      m.onclick = (ev) => {
        const it = (ev.target as Element).closest('.abov-item') as HTMLElement | null;
        if (!it) return;
        m.hidden = true;
        e.setAttribute('aria-expanded', 'false');
        hid[Number(it.dataset.i)]?.click();
      };
      e.onclick = (ev) => {
        ev.stopPropagation();
        const open = m.hidden;
        m.hidden = !open;
        e.setAttribute('aria-expanded', String(open));
      };
      bar.append(m);
    } catch { /* 顶栏重算失败不影响页面 */ }
  });
}
