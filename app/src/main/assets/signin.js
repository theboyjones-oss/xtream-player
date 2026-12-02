// PanGaze saved sign-ins: notices when you sign in to the site, so PanGaze can offer to save the details
// on this device. The page can only offer details to PanGaze; it can never read anything PanGaze has saved.
(function () {
  if (window.__pgSignin) return;
  window.__pgSignin = true;
  function vis(e) { return e && e.offsetParent !== null; }
  function userField() {
    return [].slice.call(document.querySelectorAll('input')).filter(function (i) {
      var t = (i.type || 'text').toLowerCase();
      if (!vis(i) || !(t === 'email' || t === 'text' || t === 'tel')) return false;
      var hint = [i.name, i.id, i.autocomplete, i.getAttribute('aria-label'), i.placeholder].join(' ');
      return /user|email|login|identifier|account|phone/i.test(hint);
    })[0];
  }
  function remember() { var u = userField(); if (u && u.value) try { sessionStorage.setItem('__pgUser', u.value); } catch (e) {} }
  function offer() {
    remember();
    var p = [].slice.call(document.querySelectorAll('input[type=password]')).filter(function (i) { return i.value; })[0];
    if (!p) return;
    var u = userField(), user = (u && u.value) || ''; 
    if (!user) try { user = sessionStorage.getItem('__pgUser') || ''; } catch (e) {}
    if (user && window.PGVault) window.PGVault.offer(user, p.value);
  }
  function isSubmit(b) {
    if (!b) return false;
    if (b.type === 'submit' || b.id === 'login-button') return true;
    return /^(log ?in|sign ?in|continue|next)$/i.test(((b.textContent || b.value || '') + '').trim());
  }
  document.addEventListener('submit', offer, true);
  document.addEventListener('click', function (e) { var b = e.target.closest && e.target.closest('button,[role=button],input[type=submit]'); if (isSubmit(b)) offer(); }, true);
  document.addEventListener('keydown', function (e) { if (e.key === 'Enter' && e.target && e.target.tagName === 'INPUT') offer(); }, true);
})();
