/* Standalone Legal Pages Instant Tab Switcher (externalized for strict CSP) */
(function() {
  function switchLegalTab(tab) {
    document.querySelectorAll('.legal-tab-section').forEach(function(sec) {
      sec.style.display = (sec.id === 'legalSection' + tab) ? 'block' : 'none';
    });
    document.querySelectorAll('.legal-tab-nav-btn').forEach(function(btn) {
      btn.classList.toggle('active', btn.dataset.tab === tab);
    });
    window.scrollTo({ top: 0, behavior: 'instant' });
    var subEl = document.getElementById('legalPageBrandSub');
    if (subEl) {
      if (tab === 'About') subEl.textContent = 'About Us';
      if (tab === 'Terms') subEl.textContent = 'Terms & Conditions';
      if (tab === 'Privacy') subEl.textContent = 'Privacy Policy';
    }
    var urls = { About: '/about.html', Terms: '/terms.html', Privacy: '/privacy.html' };
    if (urls[tab] && window.history && window.history.replaceState) {
      window.history.replaceState(null, '', urls[tab]);
    }
    var titles = { About: 'About Us — DayFlow', Terms: 'Terms & Conditions — DayFlow', Privacy: 'Privacy Policy — DayFlow' };
    if (titles[tab]) document.title = titles[tab];
  }

  document.querySelectorAll('.legal-tab-nav-btn').forEach(function(btn) {
    btn.addEventListener('click', function(e) {
      if (e.button !== 0 || e.ctrlKey || e.metaKey || e.shiftKey) return;
      e.preventDefault();
      switchLegalTab(btn.dataset.tab);
    });
  });

  if (window.location.hash) {
    var h = window.location.hash.toLowerCase().replace('#', '');
    if (h === 'terms') switchLegalTab('Terms');
    if (h === 'privacy') switchLegalTab('Privacy');
    if (h === 'about') switchLegalTab('About');
  }
})();
