// Built-in Captcha & Human Checkpoint Auto-Assist Content Script for Android WebView (All Frames)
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
      const init = {
        bubbles: true,
        cancelable: true,
        composed: true,
        view: window,
        clientX: cx,
        clientY: cy,
        button: 0,
      };
      try { el.dispatchEvent(new PointerEvent("pointerdown", { ...init, buttons: 1, pointerId: 1, isPrimary: true })); } catch {}
      el.dispatchEvent(new MouseEvent("mousedown", { ...init, buttons: 1 }));
      try { el.dispatchEvent(new PointerEvent("pointerup", { ...init, buttons: 0, pointerId: 1, isPrimary: true })); } catch {}
      el.dispatchEvent(new MouseEvent("mouseup", { ...init, buttons: 0 }));
      if (typeof el.click === "function") el.click();
      return true;
    } catch {
      return false;
    }
  }

  function fitChallengeInNarrowFrame() {
    const href = (window.location && window.location.href || "").toLowerCase();
    const isBframe = href.includes("recaptcha") && href.includes("bframe");
    if (!isBframe) return;
    try {
      const vw = window.innerWidth || document.documentElement.clientWidth || 0;
      if (vw > 40 && vw < 312) {
        const scale = Math.max(0.54, Math.min(1, (vw - 4) / 312));
        const root = document.documentElement;
        if (root && root.dataset.metaScaledWidth !== String(vw)) {
          root.dataset.metaScaledWidth = String(vw);
          root.style.transformOrigin = "top left";
          root.style.transform = "scale(" + scale.toFixed(3) + ")";
          root.style.width = Math.round(100 / scale) + "%";
          root.style.overflowX = "hidden";
        }
      }
    } catch {}
  }

  let lastCheckAt = 0;
  let lastSolverClickAt = 0;
  function tickAssist() {
    const now = Date.now();
    if (now - lastCheckAt < 850) return;
    lastCheckAt = now;

    const href = (window.location && window.location.href || "").toLowerCase();
    fitChallengeInNarrowFrame();

    // 1. Google reCAPTCHA anchor checkbox inside anchor iframe (or inline)
    if (href.includes("recaptcha") && (href.includes("anchor") || document.querySelector("#recaptcha-anchor"))) {
      const anchor = document.querySelector(
        "#recaptcha-anchor, .recaptcha-checkbox-border, [role='checkbox'][aria-labelledby*='recaptcha' i]"
      );
      if (anchor && isVisible(anchor)) {
        const checked =
          anchor.getAttribute("aria-checked") === "true" ||
          anchor.classList.contains("recaptcha-checkbox-checked");
        if (!checked && !anchor.dataset.autoAssistClicked) {
          anchor.dataset.autoAssistClicked = "1";
          clickSafe(anchor);
        }
      }
    }

    // 2. If an imported solver extension rendered a manual trigger button inside bframe/hcaptcha, click it safely
    if (
      (href.includes("recaptcha") && href.includes("bframe")) ||
      href.includes("hcaptcha.com") ||
      href.includes("turnstile")
    ) {
      if (now - lastSolverClickAt > 4500) {
        const solverBtn = document.querySelector(
          "#solver-button:not([disabled]), button.solver-button:not([disabled]), [id*='solver-button' i]:not([disabled]), [title*='Solve the challenge' i]:not([disabled])"
        );
        if (solverBtn && isVisible(solverBtn) && !solverBtn.dataset.metaSolverAutoTriggered) {
          solverBtn.dataset.metaSolverAutoTriggered = "1";
          lastSolverClickAt = now;
          setTimeout(() => clickSafe(solverBtn), 400);
        }
      }
    }

    // 3. Cloudflare Turnstile / generic checkbox verification
    const cfCheckbox = document.querySelector(
      'input[type="checkbox"][name*="turnstile" i], .ctp-checkbox-label input[type="checkbox"], #challenge-stage input[type="checkbox"]'
    );
    if (cfCheckbox && isVisible(cfCheckbox) && !cfCheckbox.checked && !cfCheckbox.dataset.autoAssistClicked) {
      cfCheckbox.dataset.autoAssistClicked = "1";
      clickSafe(cfCheckbox);
    }
  }

  setInterval(tickAssist, 900);
  if (document.readyState === "complete" || document.readyState === "interactive") {
    setTimeout(tickAssist, 250);
  } else {
    window.addEventListener("DOMContentLoaded", () => setTimeout(tickAssist, 250), { once: true });
  }
})();
