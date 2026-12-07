// Chrome MV3 Android WebView Shim for Meta AI Auto Task
(function () {
  if (window.__chromeAndroidShimInstalled) return;
  window.__chromeAndroidShimInstalled = true;

  window.importScripts = function () {
    // Scripts are pre-loaded via <script> tags in engine.html
  };

  let nextReqId = 1;
  const pendingCallbacks = new Map();

  function createDeferred() {
    const id = String(nextReqId++);
    let resolveFn, rejectFn;
    const promise = new Promise((resolve, reject) => {
      resolveFn = resolve;
      rejectFn = reject;
    });
    pendingCallbacks.set(id, { resolve: resolveFn, reject: rejectFn });
    return { id, promise };
  }

  window.__resolveAndroidCall = function (id, ok, resultJson, errorMsg) {
    const entry = pendingCallbacks.get(String(id));
    if (!entry) return;
    pendingCallbacks.delete(String(id));
    if (ok) {
      try {
        const parsed = resultJson === "" || resultJson === undefined ? null : JSON.parse(resultJson);
        entry.resolve(parsed);
      } catch (e) {
        entry.resolve(resultJson);
      }
    } else {
      entry.reject(new Error(errorMsg || "Android bridge call failed"));
    }
  };

  // Override fetch for external APIs (e.g. https://tempmail.plus/...) to avoid WebView CORS blocks
  const nativeFetch = typeof window.fetch === "function" ? window.fetch.bind(window) : null;
  window.fetch = function (input, init) {
    const url = typeof input === "string" ? input : (input && input.url) || "";
    const isLocalAsset = url.startsWith("https://appassets.androidplatform.net/") || url.startsWith("data:") || url.startsWith("blob:");
    if (isLocalAsset && nativeFetch) {
      return nativeFetch(input, init);
    }

    const opts = init || {};
    const method = String(opts.method || "GET").toUpperCase();
    let headersObj = {};
    if (opts.headers) {
      if (typeof opts.headers.forEach === "function") {
        opts.headers.forEach((v, k) => { headersObj[k] = v; });
      } else if (typeof opts.headers === "object") {
        headersObj = { ...opts.headers };
      }
    }
    const bodyStr = typeof opts.body === "string" ? opts.body : null;

    if (opts.signal && opts.signal.aborted) {
      return Promise.reject(new Error("Aborted"));
    }

    const { id, promise } = createDeferred();
    if (opts.signal && typeof opts.signal.addEventListener === "function") {
      opts.signal.addEventListener("abort", () => {
        if (pendingCallbacks.has(id)) {
          const entry = pendingCallbacks.get(id);
          pendingCallbacks.delete(id);
          entry.reject(new Error("Aborted"));
        }
      });
    }

    window.AndroidEngineBridge.httpRequest(
      id,
      url,
      method,
      JSON.stringify(headersObj),
      bodyStr
    );

    return promise.then((res) => {
      const respHeaders = new Headers(res.headers || {});
      return new Response(res.body || "", {
        status: Number(res.status || 200),
        statusText: String(res.statusText || "OK"),
        headers: respHeaders,
      });
    });
  };

  const runtimeMessageListeners = [];
  const runtimeInstalledListeners = [];
  const runtimeStartupListeners = [];
  const runtimeConnectListeners = [];
  const tabUpdatedListeners = [];
  const alarmListeners = [];
  const activeAlarms = new Map();

  function invokeWithCallback(promise, callback) {
    if (typeof callback === "function") {
      promise.then(
        (res) => callback(res),
        () => callback(undefined)
      );
      return;
    }
    return promise;
  }

  window.chrome = {
    runtime: {
      lastError: null,
      getURL: function (relPath) {
        const clean = String(relPath || "")
          .replace(/^\/+/, "")
          .replace(/^assets\//, "");
        return "https://appassets.androidplatform.net/assets/" + clean;
      },
      getPlatformInfo: function (callback) {
        const info = { os: "android", arch: "arm", nacl_arch: "arm" };
        if (typeof callback === "function") {
          setTimeout(() => callback(info), 0);
          return;
        }
        return Promise.resolve(info);
      },
      sendMessage: function (payload, callback) {
        try {
          window.AndroidEngineBridge.onRuntimeMessage(JSON.stringify(payload || {}));
        } catch (e) {}
        const p = Promise.resolve({ ok: true });
        return invokeWithCallback(p, callback);
      },
      onMessage: {
        addListener: function (fn) {
          if (typeof fn === "function") runtimeMessageListeners.push(fn);
        },
        removeListener: function (fn) {
          const idx = runtimeMessageListeners.indexOf(fn);
          if (idx >= 0) runtimeMessageListeners.splice(idx, 1);
        },
      },
      onInstalled: {
        addListener: function (fn) {
          if (typeof fn === "function") runtimeInstalledListeners.push(fn);
        },
      },
      onStartup: {
        addListener: function (fn) {
          if (typeof fn === "function") runtimeStartupListeners.push(fn);
        },
      },
      onConnect: {
        addListener: function (fn) {
          if (typeof fn === "function") runtimeConnectListeners.push(fn);
        },
      },
    },

    storage: {
      local: {
        get: function (keys, callback) {
          const keyList = Array.isArray(keys)
            ? keys
            : typeof keys === "string"
              ? [keys]
              : keys && typeof keys === "object"
                ? Object.keys(keys)
                : [];
          const { id, promise } = createDeferred();
          window.AndroidEngineBridge.storageGet(id, JSON.stringify(keyList));
          return invokeWithCallback(promise, callback);
        },
        set: function (items, callback) {
          const { id, promise } = createDeferred();
          window.AndroidEngineBridge.storageSet(id, JSON.stringify(items || {}));
          return invokeWithCallback(promise, callback);
        },
        remove: function (keys, callback) {
          const keyList = Array.isArray(keys) ? keys : [keys];
          const { id, promise } = createDeferred();
          window.AndroidEngineBridge.storageRemove(id, JSON.stringify(keyList));
          return invokeWithCallback(promise, callback);
        },
      },
      onChanged: {
        addListener: function () {},
      },
    },

    tabs: {
      get: function (tabId, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.tabsGet(id, Number(tabId) || 0);
        return invokeWithCallback(promise, callback);
      },
      query: function (queryInfo, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.tabsQuery(id, JSON.stringify(queryInfo || {}));
        return invokeWithCallback(promise, callback);
      },
      update: function (tabId, updateProperties, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.tabsUpdate(
          id,
          Number(tabId) || 0,
          JSON.stringify(updateProperties || {})
        );
        return invokeWithCallback(promise, callback);
      },
      create: function (createProperties, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.tabsCreate(id, JSON.stringify(createProperties || {}));
        return invokeWithCallback(promise, callback);
      },
      reload: function (tabId, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.tabsReload(id, Number(tabId) || 0);
        return invokeWithCallback(promise, callback);
      },
      remove: function (tabId, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.tabsRemove(id, Number(tabId) || 0);
        return invokeWithCallback(promise, callback);
      },
      sendMessage: function (_tabId, _payload, callback) {
        const p = Promise.resolve();
        return invokeWithCallback(p, callback);
      },
      onUpdated: {
        addListener: function (fn) {
          if (typeof fn === "function") tabUpdatedListeners.push(fn);
        },
        removeListener: function (fn) {
          const idx = tabUpdatedListeners.indexOf(fn);
          if (idx >= 0) tabUpdatedListeners.splice(idx, 1);
        },
      },
    },

    scripting: {
      executeScript: function (injection) {
        if (!injection) return Promise.resolve([]);
        if (Array.isArray(injection.files) && injection.files.length > 0) {
          return Promise.resolve([]);
        }
        if (typeof injection.func !== "function") {
          return Promise.resolve([]);
        }
        const tabId = (injection.target && injection.target.tabId) || 0;
        const allFrames = Boolean(injection.target && injection.target.allFrames);
        const fnSource = injection.func.toString();
        const argsJson = JSON.stringify(Array.isArray(injection.args) ? injection.args : []);
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.executeScript(
          id,
          Number(tabId),
          allFrames,
          fnSource,
          argsJson
        );
        return promise;
      },
    },

    cookies: {
      getAll: function (details, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.cookiesGetAll(id, JSON.stringify(details || {}));
        return invokeWithCallback(promise, callback);
      },
      remove: function (details, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.cookiesRemove(id, JSON.stringify(details || {}));
        return invokeWithCallback(promise, callback);
      },
    },

    browsingData: {
      removeOrigins: function (options, dataToRemove) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.browsingDataRemove(
          id,
          JSON.stringify({ options: options || {}, dataToRemove: dataToRemove || {} })
        );
        return promise;
      },
      remove: function (options, dataToRemove) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.browsingDataRemove(
          id,
          JSON.stringify({ options: options || {}, dataToRemove: dataToRemove || {} })
        );
        return promise;
      },
    },

    downloads: {
      download: function (options, callback) {
        const { id, promise } = createDeferred();
        window.AndroidEngineBridge.downloadsDownload(
          id,
          String((options && options.url) || ""),
          String((options && options.filename) || "meta_vault.xlsx")
        );
        return invokeWithCallback(promise, callback);
      },
    },

    declarativeNetRequest: {
      updateSessionRules: function (options) {
        const { id, promise } = createDeferred();
        const hasAdd = Array.isArray(options && options.addRules) && options.addRules.length > 0;
        window.AndroidEngineBridge.setBlockMedia(id, hasAdd);
        return promise;
      },
    },

    alarms: {
      create: function (name, alarmInfo) {
        if (activeAlarms.has(name)) {
          clearInterval(activeAlarms.get(name));
        }
        const periodMs = Math.max(10000, Number((alarmInfo && alarmInfo.periodInMinutes) || 0.5) * 60000);
        const timer = setInterval(() => {
          alarmListeners.forEach((fn) => {
            try { fn({ name }); } catch {}
          });
        }, periodMs);
        activeAlarms.set(name, timer);
      },
      clear: function (name) {
        if (activeAlarms.has(name)) {
          clearInterval(activeAlarms.get(name));
          activeAlarms.delete(name);
        }
        return Promise.resolve(true);
      },
      onAlarm: {
        addListener: function (fn) {
          if (typeof fn === "function") alarmListeners.push(fn);
        },
      },
    },
  };

  window.__dispatchRuntimeCommand = function (callId, messageObj) {
    let responded = false;
    const sendResponse = function (resp) {
      if (responded) return;
      responded = true;
      try {
        window.AndroidEngineBridge.onCommandResponse(String(callId), JSON.stringify(resp || {}));
      } catch {}
    };

    for (const fn of runtimeMessageListeners) {
      try {
        const asyncRet = fn(messageObj, { id: "android-host" }, sendResponse);
        if (asyncRet !== true && !responded) {
          // Listener handled synchronously without sendResponse
        }
      } catch (err) {
        sendResponse({ ok: false, error: String((err && err.message) || err) });
      }
    }
  };

  window.__dispatchTabUpdated = function (tabId, changeInfo, tab) {
    for (const fn of tabUpdatedListeners) {
      try {
        fn(Number(tabId), changeInfo || {}, tab || {});
      } catch {}
    }
  };

  window.__fireInstalled = function () {
    for (const fn of runtimeInstalledListeners) {
      try { fn({ reason: "install" }); } catch {}
    }
  };
})();
