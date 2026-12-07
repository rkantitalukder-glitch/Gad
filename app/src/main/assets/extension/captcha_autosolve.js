// Built-in Captcha & Human Checkpoint Auto-Assist Content Script for Android WebView
(function () {
  if (window.__metaAutoCaptchaAssistInstalled) return;
  window.__metaAutoCaptchaAssistInstalled = true;

  function isVisible(el) {
    if (!el) return false;
    try {
      const st = window.getComputedStyle(el);
      if (st.display === "none" || st.visibility === "hidden" || st.opacity === "0") return false;
      const r = el.getBoundingClientRect();
      return r.width > 4 && r.height > 4;
    } catch {
      return false;
    }
  }

  function clickSafe(el) {
    if (!el) return false;
    try {
      const r = el.getBoundingClientRect();
      const cx = r.left + r.width / 2;
      const cy = r.top + r.height / 2;
      const init = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0 };
      try { el.dispatchEvent(new PointerEvent("pointerdown", { ...init, buttons: 1, pointerId: 1, isPrimary: true })); } catch {}
      el.dispatchEvent(new MouseEvent("mousedown", { ...init, buttons: 1 }));
      try { el.dispatchEvent(new PointerEvent("pointerup", { ...init, buttons: 0, pointerId: 1, isPrimary: true })); } catch {}
      el.dispatchEvent(new MouseEvent("mouseup", { ...init, buttons: 0 }));
      el.click();
      return true;
    } catch {
      return false;
    }
  }

  let lastCheckAt = 0;
  function tickAssist() {
    const now = Date.now();
    if (now - lastCheckAt < 900) return;
    lastCheckAt = now;

    // 1. reCAPTCHA anchor checkbox (if inside anchor frame or accessible)
    const anchor = document.querySelector("#recaptcha-anchor, .recaptcha-checkbox-border, [role='checkbox'][aria-labelledby*='recaptcha' i]");
    if (anchor && isVisible(anchor)) {
      const checked = anchor.getAttribute("aria-checked") === "true" || anchor.classList.contains("recaptcha-checkbox-checked");
      if (!checked && !anchor.dataset.autoAssistClicked) {
        anchor.dataset.autoAssistClicked = "1";
        clickSafe(anchor);
      }
    }

    // 2. Cloudflare Turnstile / generic checkbox verification
    const cfCheckbox = document.querySelector('input[type="checkbox"][name*="turnstile" i], .ctp-checkbox-label input[type="checkbox"]');
    if (cfCheckbox && isVisible(cfCheckbox) && !cfCheckbox.checked && !cfCheckbox.dataset.autoAssistClicked) {
      cfCheckbox.dataset.autoAssistClicked = "1";
      clickSafe(cfCheckbox);
    }
  }

  setInterval(tickAssist, 950);
  if (document.readyState === "complete" || document.readyState === "interactive") {
    setTimeout(tickAssist, 300);
  } else {
    window.addEventListener("DOMContentLoaded", () => setTimeout(tickAssist, 300), { once: true });
  }
})();
