// Loads the usage tables into the View usage dialog on the AI page when the dialog opens.
Behaviour.specify(
  ".ai-usage-dialog__loader",
  "ai-usage-dialog",
  0,
  function (loader) {
    fetch(loader.dataset.url, { headers: crumb.wrap({}) })
      .then(function (rsp) {
        if (!rsp.ok) {
          throw new Error("HTTP " + rsp.status);
        }
        return rsp.text();
      })
      .then(function (html) {
        loader.innerHTML = html;
        loader.classList.remove("ai-usage-dialog__loader");
      })
      .catch(function () {
        loader.textContent = loader.dataset.error;
      });
  },
);
