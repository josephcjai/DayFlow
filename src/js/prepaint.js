/* Immediate Pre-Paint State & Theme Guard (externalized for strict CSP without unsafe-inline) */
(function() {
  try {
    var token = localStorage.getItem('dayflow_token');
    var user = localStorage.getItem('dayflow_user');
    if (token && user) {
      document.documentElement.classList.add('user-authenticated');
    }
    var rawSettings = localStorage.getItem('dayflow_user_settings');
    if (rawSettings) {
      var s = JSON.parse(rawSettings);
      if (s && s.themeMode) {
        document.documentElement.setAttribute('data-theme', s.themeMode);
      }
    }
  } catch (e) {}
})();
