/*
 * Keeps the summaries next to the provider settings in step with the form, before it is saved: the order the
 * providers on the AI page are tried in and its local-to-hosted warnings, and the allowed providers on a folder's
 * page.
 */
(function () {
  function format(template, args) {
    return template.replace(/\{(\d)\}/g, function (m, i) {
      return args[Number(i)];
    });
  }

  /** The nearest ancestor of el that contains an element matching selector. */
  function scopeOf(el, selector) {
    var at = el.parentElement;
    while (at && !at.querySelector(selector)) {
      at = at.parentElement;
    }
    return at;
  }

  /** The providers of the list, in the order shown, with their names and whether they are turned on. */
  function listed(scope) {
    var out = [];
    scope.querySelectorAll(".repeated-chunk:not(.to-be-removed)").forEach(function (chunk) {
      // Only the providers themselves, not lists inside a provider's settings
      if (chunk.parentElement.closest(".repeated-chunk")) {
        return;
      }
      var name = chunk.querySelector("input[name='_.name']");
      var enabled = chunk.querySelector("input[name='_.enabled']");
      if (name && name.value.trim()) {
        out.push({ name: name.value.trim(), enabled: !enabled || enabled.checked });
      }
    });
    return out;
  }

  function updateChain(el) {
    var local = {};
    JSON.parse(el.dataset.providers || "[]").forEach(function (p) {
      local[p.name] = p.local;
    });
    var providers = listed(el.closest(".ai-providers-order"));
    var on = providers.filter(function (p) {
      return p.enabled;
    });
    var names = (on.length > 0 ? on : providers.slice(0, 1)).map(function (p) {
      return p.name;
    });
    el.textContent = format(el.dataset.template, [
      names.length > 0 ? names.join(" → ") : el.dataset.none,
    ]);
    var warnings = el.closest(".ai-providers-order").querySelector(".ai-order-warnings");
    if (!warnings) {
      return;
    }
    warnings.textContent = "";
    for (var i = 1; i < names.length; i++) {
      // Providers added in this form are not known to be local or hosted until saved
      if (local[names[i - 1]] === true && local[names[i]] === false) {
        var w = document.createElement("div");
        w.className = "warning";
        w.textContent = format(el.dataset.warning, [names[i - 1], names[i]]);
        warnings.appendChild(w);
      }
    }
  }

  function updateAllowed(el) {
    var scope = scopeOf(el, "input[name='limitProviders']");
    if (!scope) {
      return;
    }
    if (!scope.querySelector("input[name='limitProviders']").checked) {
      el.textContent = el.dataset.off;
      return;
    }
    var names = [];
    scope.querySelectorAll(".ai-allowed-provider").forEach(function (row) {
      var box = row.querySelector("input[type='checkbox']");
      if (box && box.checked && row.dataset.refused !== "true" && row.dataset.missing !== "true") {
        names.push(row.dataset.name);
      }
    });
    el.textContent = format(el.dataset.on, [names.length > 0 ? names.join(", ") : el.dataset.none]);
  }

  function updateAll() {
    document.querySelectorAll(".ai-chain-live").forEach(updateChain);
    document.querySelectorAll(".ai-allowed-live").forEach(updateAllowed);
  }

  function observe() {
    // Providers added, removed or dragged into another order
    var observer = new MutationObserver(function (mutations) {
      if (
        mutations.some(function (m) {
          return m.type === "childList" && !m.target.closest(".ai-chain-live, .ai-order-warnings");
        })
      ) {
        updateAll();
      }
    });
    document.querySelectorAll(".ai-providers-order").forEach(function (list) {
      observer.observe(list, { childList: true, subtree: true });
    });
  }

  document.addEventListener("change", updateAll);
  document.addEventListener("input", function (e) {
    if (e.target.name === "_.name") {
      updateAll();
    }
  });
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", observe);
  } else {
    observe();
  }
})();
