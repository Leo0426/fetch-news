(() => {
  const reveal = document.querySelector('.reveal');
  if (reveal) {
    const secret = document.getElementById(reveal.getAttribute('aria-controls'));
    reveal.addEventListener('click', () => {
      const visible = secret.type === 'password';
      secret.type = visible ? 'text' : 'password';
      reveal.setAttribute('aria-pressed', String(visible));
    });
    reveal.hidden = false;
  }

  // Keep keyboard-first sign-in on desktop without opening the phone's on-screen keyboard.
  if (window.matchMedia('(min-width: 701px) and (pointer: fine)').matches
      && document.activeElement === document.body) {
    document.querySelector('.auth-fields input:not([type="hidden"])').focus({ preventScroll: true });
  }
})();
