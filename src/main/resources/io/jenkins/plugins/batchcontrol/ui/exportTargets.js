/*
 * D-89 (docs/DESIGN-RECORD-EXPORT.md section 8): the actions of the record export target list of
 * the Batch Control configuration (BatchControlGlobalConfiguration/config.jelly, the element
 * carrying data-batch-control-export-list), rendered only for Overall/Administer, on the Batch
 * Control page and on Manage Jenkins > System. An adjunct, so the page needs no inline script.
 *
 * Retry now and Resend... act on the saved target, so they are not part of the configuration form:
 * each button (tags/exportTargetActions.jelly, type="button") carries the target's saved name and
 * the absolute URL of its endpoint (BatchControlConfigurationLink#doExportRetry / #doExportResend,
 * @RequirePOST, Overall/Administer). A click posts a form of its own, built here outside the
 * configuration form, with core's crumb (crumb.appendToForm); the server answers with a redirect to
 * the Batch Control configuration.
 *
 * Save first: posting leaves the page, so while the configuration form has unsaved changes (a field
 * changed by the user, a block added or removed) the button explains that instead of acting.
 * Programmatic changes (core filling a list box) do not count: only trusted input events do.
 *
 * Resend asks for the month first in core's dialog (window.dialog.form), listing the retained months
 * (data-batch-control-export-months on the list, newest first); OK then posts the target and the
 * month as Retry now posts its target.
 *
 * Remove (design section 8): core's delete button removes a block at once. For a saved target that
 * holds retention or may have unsent records the status line carries a message
 * (data-batch-control-export-remove); the delete is held back until the administrator confirms it in
 * core's confirmation dialog (window.dialog.confirm, destructive). The block leaves the list, and the
 * removal takes effect when the configuration is saved. Without core's dialog the button deletes as
 * before.
 *
 * Text only: every value (a target name, a month) is set with textContent or as a form value,
 * never as HTML. Without JavaScript the buttons do nothing and the delete needs no confirmation.
 */
(function () {
  var LIST_SELECTOR = "[data-batch-control-export-list]";
  var ACTION_SELECTOR = "[data-batch-control-export-action]";
  var REMOVE_SELECTOR = "[data-batch-control-export-remove]";

  // Forms whose user made a change since the page loaded.
  var changedForms = [];

  function formOf(element) {
    return element instanceof Element ? element.closest("form") : null;
  }

  function markChanged(form) {
    if (form && changedForms.indexOf(form) === -1) {
      changedForms.push(form);
    }
  }

  function trackChange(event) {
    if (!event.isTrusted) {
      return; // a script's own change, such as core filling a list box
    }
    var form = formOf(event.target);
    if (form && form.querySelector(LIST_SELECTOR)) {
      markChanged(form);
    }
  }

  document.addEventListener("input", trackChange, true);
  document.addEventListener("change", trackChange, true);

  // A block deleted (core's delete button, clicked by the user) or added (core inserts the new
  // block with the classes "repeated-chunk fade-in"; blocks the server rendered never have
  // "fade-in") in any list of the form is a change too.
  document.addEventListener(
    "click",
    function (event) {
      var target = event.target instanceof Element ? event.target : null;
      var control = target && event.isTrusted ? target.closest(".repeatable-delete") : null;
      var form = control ? formOf(control) : null;
      if (form && form.querySelector(LIST_SELECTOR)) {
        markChanged(form);
      }
    },
    true,
  );

  if (typeof MutationObserver === "function") {
    new MutationObserver(function (records) {
      records.forEach(function (record) {
        Array.prototype.forEach.call(record.addedNodes, function (node) {
          if (node instanceof Element && node.classList.contains("repeated-chunk") && node.classList.contains("fade-in")) {
            var form = formOf(node);
            if (form && form.querySelector(LIST_SELECTOR)) {
              markChanged(form);
            }
          }
        });
      });
    }).observe(document.documentElement, { childList: true, subtree: true });
  }

  function hasDialog(name) {
    return window.dialog && typeof window.dialog[name] === "function";
  }

  function saveFirst(button, action) {
    var message =
      action +
      " acts on the saved target. Save the configuration first, or reload the page to discard your changes, then use " +
      action +
      " again.";
    if (hasDialog("alert")) {
      window.dialog.alert("Save your changes first", { message: message });
    }
  }

  function postForm(url, fields) {
    var form = document.createElement("form");
    form.method = "post";
    form.action = url;
    form.className = "no-json";
    Object.keys(fields).forEach(function (name) {
      var input = document.createElement("input");
      input.type = "hidden";
      input.name = name;
      input.value = fields[name];
      form.appendChild(input);
    });
    if (window.crumb && typeof window.crumb.appendToForm === "function") {
      window.crumb.appendToForm(form);
    }
    document.body.appendChild(form);
    form.submit();
  }

  function element(tag, className, text) {
    var e = document.createElement(tag);
    if (className) {
      e.className = className;
    }
    if (text != null) {
      e.textContent = text;
    }
    return e;
  }

  // The Resend dialog's form: only the month is read from it (core's dialog gives its FormData);
  // postForm then sends the target and the month with the crumb.
  function resendForm(months) {
    var form = element("form", "no-json");
    var item = element("div", "jenkins-form-item");
    var selectId = "batch-control-resend-month";
    var label = element("label", "jenkins-form-label", "From month");
    label.setAttribute("for", selectId);
    item.appendChild(label);
    var wrapper = element("div", "jenkins-select");
    var select = element("select", "jenkins-select__input");
    select.name = "month";
    select.id = selectId;
    months.forEach(function (month) {
      var option = element("option", null, month);
      option.value = month;
      select.appendChild(option);
    });
    wrapper.appendChild(select);
    item.appendChild(wrapper);
    // Inside the form item, whose bottom margin keeps the text clear of the dialog's button bar.
    item.appendChild(
      element(
        "p",
        "jenkins-form-description jenkins-!-margin-top-2",
        "The target goes back to the beginning of that month and sends the current state of every entity again." +
          " Events the target already has are ignored. The resend is recorded in the change history.",
      ),
    );
    form.appendChild(item);
    form.addEventListener("submit", function (event) {
      event.preventDefault(); // Enter in the dialog: core's dialog handles it as OK
    });
    return form;
  }

  function monthsOf(button) {
    var list = button.closest(LIST_SELECTOR);
    var text = list ? list.getAttribute("data-batch-control-export-months") || "" : "";
    return text.split(" ").filter(function (m) {
      return /^[0-9]{4}-[0-9]{2}$/.test(m);
    });
  }

  document.addEventListener("click", function (event) {
    var target = event.target instanceof Element ? event.target : null;
    var button = target ? target.closest(ACTION_SELECTOR) : null;
    if (!button || !button.closest(LIST_SELECTOR)) {
      return;
    }
    event.preventDefault();
    var action = button.getAttribute("data-batch-control-export-action");
    var name = button.getAttribute("data-batch-control-export-target");
    var url = button.getAttribute("data-batch-control-export-url");
    if (!name || !url) {
      return;
    }
    if (changedForms.indexOf(formOf(button)) !== -1) {
      saveFirst(button, action === "retry" ? "Retry now" : "Resend");
      return;
    }
    if (action === "retry") {
      postForm(url, { target: name });
      return;
    }
    if (action === "resend") {
      var months = monthsOf(button);
      if (!hasDialog("form") || months.length === 0) {
        return;
      }
      window.dialog
        .form(resendForm(months), {
          title: "Resend records to " + name + "?",
          okText: "Resend",
          submitButton: false,
          minWidth: "min(450px, 100vw)",
          maxWidth: "550px",
        })
        .then(
          function (data) {
            var month = data && typeof data.get === "function" ? data.get("month") : null;
            if (month && months.indexOf(month) !== -1) {
              postForm(url, { target: name, month: month });
            }
          },
          function () {
            // Cancelled or dismissed: nothing is sent.
          },
        );
    }
  });

  // Capture phase on the document runs before core's own listener on the delete button, so the
  // block stays until the administrator confirms.
  document.addEventListener(
    "click",
    function (event) {
      var target = event.target instanceof Element ? event.target : null;
      var button = target ? target.closest(".repeatable-delete") : null;
      if (!button || button.batchControlRemoveConfirmed || !button.closest(LIST_SELECTOR)) {
        return;
      }
      var block = button.closest(".repeated-chunk");
      if (!block || block.parentElement !== button.closest(".hetero-list-container")) {
        return;
      }
      var status = block.querySelector(REMOVE_SELECTOR);
      var message = status ? status.getAttribute("data-batch-control-export-remove") : null;
      if (!message || !hasDialog("confirm")) {
        return;
      }
      event.preventDefault();
      event.stopPropagation();
      window.dialog
        .confirm(status.getAttribute("data-batch-control-export-remove-title") || "Remove this target?", {
          message: message,
          type: "destructive",
          okText: "Remove",
        })
        .then(
          function () {
            button.batchControlRemoveConfirmed = true;
            button.click();
          },
          function () {
            // Cancelled: the block stays.
          },
        );
    },
    true,
  );
})();
