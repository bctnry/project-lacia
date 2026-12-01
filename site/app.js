(() => {
  'use strict';

  const root = document.documentElement;
  root.classList.add('js');

  /* Scroll progress */

  const progress = document.querySelector('[data-progress]');
  const header = document.querySelector('[data-header]');

  const updateProgress = () => {
    const max = root.scrollHeight - window.innerHeight;
    const value = max > 0 ? Math.min(1, Math.max(0, window.scrollY / max)) : 0;
    if (progress) progress.style.transform = `scaleX(${value})`;
    if (header) header.classList.toggle('is-scrolled', window.scrollY > 24);
  };

  let progressQueued = false;
  const queueProgress = () => {
    if (progressQueued) return;
    progressQueued = true;
    window.requestAnimationFrame(() => {
      updateProgress();
      progressQueued = false;
    });
  };

  window.addEventListener('scroll', queueProgress, { passive: true });
  window.addEventListener('resize', queueProgress);
  updateProgress();

  /* Section links stay current */

  const sectionLinks = [...document.querySelectorAll('.site-nav a, .menu-panel a')]
    .map((link) => {
      const href = link.getAttribute('href') || '';
      return href.startsWith('#') ? { link, id: href.slice(1) } : null;
    })
    .filter(Boolean);

  const setActiveSection = (id) => {
    sectionLinks.forEach(({ link, id: linkId }) => {
      const active = linkId === id;
      link.classList.toggle('is-active', active);
      if (active) {
        link.setAttribute('aria-current', 'location');
      } else {
        link.removeAttribute('aria-current');
      }
    });
  };

  if ('IntersectionObserver' in window) {
    const sections = [...document.querySelectorAll('main section[id]')];
    const spy = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) setActiveSection(entry.target.id);
        });
      },
      { rootMargin: '-42% 0px -54% 0px', threshold: 0 }
    );
    sections.forEach((section) => spy.observe(section));
  }

  /* Reveal on scroll */

  const revealItems = [...document.querySelectorAll('[data-reveal]')];

  if ('IntersectionObserver' in window && !window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
    const revealObserver = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (!entry.isIntersecting) return;
          entry.target.classList.add('is-in');
          revealObserver.unobserve(entry.target);
        });
      },
      { rootMargin: '0px 0px -8% 0px', threshold: 0.08 }
    );
    revealItems.forEach((item) => revealObserver.observe(item));
  } else {
    revealItems.forEach((item) => item.classList.add('is-in'));
  }

  /* Signal path tabs */

  const tabs = [...document.querySelectorAll('.path-rail [role="tab"]')];

  const selectTab = (tab, moveFocus = false) => {
    tabs.forEach((item) => {
      const selected = item === tab;
      item.setAttribute('aria-selected', String(selected));
      item.tabIndex = selected ? 0 : -1;
      const panel = document.getElementById(item.getAttribute('aria-controls') || '');
      if (panel) panel.hidden = !selected;
    });
    if (moveFocus) tab.focus();
  };

  tabs.forEach((tab, index) => {
    tab.addEventListener('click', () => selectTab(tab));
    tab.addEventListener('keydown', (event) => {
      let nextIndex = null;
      if (event.key === 'ArrowRight' || event.key === 'ArrowDown') nextIndex = (index + 1) % tabs.length;
      if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') nextIndex = (index - 1 + tabs.length) % tabs.length;
      if (event.key === 'Home') nextIndex = 0;
      if (event.key === 'End') nextIndex = tabs.length - 1;
      if (nextIndex === null) return;
      event.preventDefault();
      selectTab(tabs[nextIndex], true);
    });
  });

  /* Mobile menu */

  const menuToggle = document.querySelector('[data-menu-toggle]');
  const menuPanel = document.querySelector('[data-menu-panel]');
  const main = document.querySelector('main');
  const footer = document.querySelector('footer');

  const setMenu = (open, restoreFocus = false) => {
    if (!menuToggle || !menuPanel) return;
    menuPanel.hidden = !open;
    menuToggle.setAttribute('aria-expanded', String(open));
    menuToggle.querySelector('.menu-toggle-label').textContent = open ? 'CLOSE' : 'MENU';
    document.body.classList.toggle('menu-open', open);
    if (main) main.inert = open;
    if (footer) footer.inert = open;

    if (open) {
      const firstLink = menuPanel.querySelector('a');
      if (firstLink) firstLink.focus();
    } else if (restoreFocus) {
      menuToggle.focus();
    }
  };

  if (menuToggle && menuPanel) {
    menuToggle.addEventListener('click', () => {
      const open = menuToggle.getAttribute('aria-expanded') !== 'true';
      setMenu(open);
    });

    menuPanel.querySelectorAll('a').forEach((link) => {
      link.addEventListener('click', () => {
        const id = (link.getAttribute('href') || '').slice(1);
        setMenu(false);
        const target = document.getElementById(id);
        const heading = target ? target.querySelector('h2') : null;
        if (heading) {
          heading.setAttribute('tabindex', '-1');
          window.requestAnimationFrame(() => heading.focus({ preventScroll: true }));
        }
      });
    });

    document.addEventListener('keydown', (event) => {
      if (event.key === 'Escape' && menuToggle.getAttribute('aria-expanded') === 'true') {
        setMenu(false, true);
      }
    });

    const wide = window.matchMedia('(min-width: 961px)');
    wide.addEventListener('change', (event) => {
      if (event.matches) setMenu(false);
    });
  }

  /* Copy buttons */

  const copyStatus = document.getElementById('copy-status');

  const copyText = async (text) => {
    if (navigator.clipboard && window.isSecureContext) {
      try {
        await navigator.clipboard.writeText(text);
        return true;
      } catch {
        /* Fall through to the selection-based copy path. */
      }
    }
    const field = document.createElement('textarea');
    field.value = text;
    field.setAttribute('readonly', '');
    field.style.position = 'fixed';
    field.style.top = '-1000px';
    document.body.appendChild(field);
    field.select();
    let ok = false;
    try {
      ok = document.execCommand('copy');
    } catch {
      ok = false;
    }
    document.body.removeChild(field);
    return ok;
  };

  document.querySelectorAll('[data-copy]').forEach((button) => {
    button.addEventListener('click', async () => {
      const block = button.closest('.code');
      const code = block ? block.querySelector('code') : null;
      if (!code) return;
      const label = button.dataset.label || button.textContent;
      button.dataset.label = label;
      const text = code.innerText.replace(/\s+$/, '');
      let ok = false;
      try {
        ok = await copyText(text);
      } catch {
        ok = false;
      }

      button.textContent = ok ? 'COPIED' : 'FAILED';
      if (!ok) {
        const range = document.createRange();
        range.selectNodeContents(code);
        const selection = window.getSelection();
        if (selection) {
          selection.removeAllRanges();
          selection.addRange(range);
        }
      }
      if (copyStatus) {
        copyStatus.textContent = ok
          ? 'Command copied to the clipboard.'
          : 'The clipboard was unavailable. The command text is selected; copy it manually.';
      }

      window.setTimeout(() => {
        button.textContent = label;
      }, 1800);
    });
  });
})();
