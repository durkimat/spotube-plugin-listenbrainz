package org.spotube.brainz

/**
 * Replaces the old SpotubeForm dialog: Spotube 6 plugins collect input through their own
 * HTML page in the WebView and send it back with `window.sendMessage`.
 */
internal fun loginPage(): String = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Connect ListenBrainz</title>
<style>
  :root { color-scheme: light dark; --accent: #eb743b; --bg: #f6f6f6; --card: #fff; --fg: #1d1d1d; --muted: #666; --border: #d0d0d0; }
  @media (prefers-color-scheme: dark) { :root { --bg: #121212; --card: #1e1e1e; --fg: #eee; --muted: #aaa; --border: #3a3a3a; } }
  * { box-sizing: border-box; }
  body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center; background: var(--bg); color: var(--fg); font: 15px/1.45 system-ui, sans-serif; padding: 16px; }
  .card { width: 100%; max-width: 440px; background: var(--card); border: 1px solid var(--border); border-radius: 14px; padding: 24px; }
  h1 { font-size: 20px; margin: 0 0 4px; }
  p { margin: 0 0 16px; color: var(--muted); }
  label { display: block; font-weight: 600; margin: 14px 0 6px; }
  input { width: 100%; padding: 10px 12px; border-radius: 8px; border: 1px solid var(--border); background: transparent; color: var(--fg); font: inherit; }
  details { margin-top: 14px; } summary { cursor: pointer; color: var(--muted); }
  button { margin-top: 20px; width: 100%; padding: 11px; border: 0; border-radius: 8px; background: var(--accent); color: #fff; font: 600 15px system-ui, sans-serif; cursor: pointer; }
  button:disabled { opacity: .6; cursor: default; }
  .error { color: #e5484d; min-height: 1.2em; margin: 12px 0 0; }
  a { color: var(--accent); }
</style>
</head>
<body>
<main class="card">
  <h1>Connect ListenBrainz</h1>
  <p>Paste your user token from <a href="https://listenbrainz.org/settings/" target="_blank" rel="noopener">ListenBrainz &rsaquo; Settings &rsaquo; User token</a>.</p>
  <form id="login-form">
    <label for="token">ListenBrainz user token</label>
    <input id="token" name="token" type="password" autocomplete="off" required>
    <details>
      <summary>Custom server (optional)</summary>
      <label for="mb_url">MusicBrainz instance URL</label>
      <input id="mb_url" name="mb_url" type="url" value="${Session.DEFAULT_MB_URL}" required>
      <label for="lb_url">ListenBrainz API URL</label>
      <input id="lb_url" name="lb_url" type="url" value="${Session.DEFAULT_LB_URL}" required>
    </details>
    <p id="error" class="error" role="alert" aria-live="polite"></p>
    <button id="submit" type="submit">Connect</button>
  </form>
</main>
<script>
  const form = document.getElementById('login-form');
  const submit = document.getElementById('submit');
  const error = document.getElementById('error');

  // Spotube's `window.sendMessage` bridge isn't always injected into plugin HTML pages (seen on
  // Linux desktop). So the submission is also parked in `window.__brainzPending`, which the
  // plugin polls with evaluateJavaScript. Either route works; the nonce stops double handling.
  function trySend(payload) {
    try {
      if (typeof window.sendMessage === 'function') { window.sendMessage(payload); return; }
      if (window.kmpJsBridge && typeof window.kmpJsBridge.callNative === 'function') {
        window.kmpJsBridge.callNative('sendMessage', payload);
      }
    } catch (e) { /* the polling route still delivers it */ }
  }

  window.showLoginError = (message) => {
    error.textContent = message;
    submit.disabled = false;
    submit.textContent = 'Try again';
  };

  form.addEventListener('submit', (event) => {
    event.preventDefault();
    error.textContent = '';
    submit.disabled = true;
    submit.textContent = 'Checking token…';
    const payload = JSON.stringify({
      type: '$LOGIN_MESSAGE_TYPE',
      nonce: String(Date.now()) + Math.random().toString(16).slice(2),
      token: document.getElementById('token').value.trim(),
      mbUrl: document.getElementById('mb_url').value.trim(),
      lbUrl: document.getElementById('lb_url').value.trim(),
    });
    window.__brainzPending = payload;
    trySend(payload);
  });
</script>
</body>
</html>
""".trimIndent()

internal const val LOGIN_MESSAGE_TYPE = "brainz-login"
