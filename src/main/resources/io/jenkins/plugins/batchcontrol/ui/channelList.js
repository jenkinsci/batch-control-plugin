/*
 * D-88 UX follow-up: the chat and webhook channel list of the Batch Control configuration
 * (BatchControlGlobalConfiguration/config.jelly). The list is core's hetero list inside the element
 * carrying data-batch-control-channel-list, rendered only for Overall/Administer, on the Batch
 * Control page and on Manage Jenkins > System. An adjunct, so the page needs no inline script (CSP).
 *
 * UX-3 (b): a channel block whose trimmed, non-blank name equals another block's trimmed name
 * (case-sensitive) shows <div class="error batch-control-duplicate-name"> under its Name field.
 * The names are trimmed as the server trims them (Java's String#trim). The marks are computed when
 * the page loads, so a refused save, shown again with what was typed (D-53), marks the blocks; on
 * every input in a Name field; and when a channel is added or deleted. A block being deleted (core's
 * "fade-out") no longer counts. The server refuses such a save anyway (A1, UX-3 (a)); the marks only
 * point at the blocks.
 *
 * UX-4: Escape while the list's "Add channel" menu is open closes it and puts the focus back on its
 * button. Core's menu closes on Escape only while the focus is inside it, and then leaves the focus
 * nowhere; after a click on the button the focus is on the button, so Escape did nothing.
 *
 * D-89: the record export target list (the element carrying data-batch-control-export-list, the
 * same hetero list markup) gets both behaviours too, with its own words and the server's own name
 * rule for targets: names are compared without case and without trimming (ExportTarget names are
 * stored as typed and compared lower-cased), and a blank name is never marked.
 *
 * Text only (textContent), never HTML. Without JavaScript nothing is marked and the save is still
 * refused with its message.
 */
(function () {
  var LIST_SELECTOR = "[data-batch-control-channel-list], [data-batch-control-export-list]";
  var MARK_CLASS = "batch-control-duplicate-name";
  var MARK_TEXT = "Another channel in this list has the same name.";
  var EXPORT_MARK_TEXT = "Another target in this list has the same name.";
  var NAME_SELECTOR = 'input[name="_.name"]';

  function isExportList(list) {
    return list.hasAttribute("data-batch-control-export-list");
  }

  // The key two blocks of one list must not share ("" for a name that is never marked): a channel
  // name as the server trims it; a target name as typed, without case (ASCII only, so the
  // browser's lower case is the server's Locale.ROOT one).
  function nameKey(list, value) {
    if (isExportList(list)) {
      return value.trim() === "" ? "" : value.toLowerCase();
    }
    return trimLikeJava(value);
  }

  // Java's String#trim, which the server's name check uses: drops code units up to U+0020 at
  // either end (and nothing else, so a name the server keeps distinct is not marked).
  function trimLikeJava(value) {
    var start = 0;
    var end = value.length;
    while (start < end && value.charCodeAt(start) <= 0x20) {
      start++;
    }
    while (end > start && value.charCodeAt(end - 1) <= 0x20) {
      end--;
    }
    return value.substring(start, end);
  }

  function heteroList(list) {
    return list.querySelector(".hetero-list-container");
  }

  // The channel blocks of the list, in page order, without one being deleted.
  function blocks(list) {
    var container = heteroList(list);
    var result = [];
    if (!container) {
      return result;
    }
    for (var i = 0; i < container.children.length; i++) {
      var child = container.children[i];
      if (child.classList.contains("repeated-chunk") && !child.classList.contains("fade-out")) {
        result.push(child);
      }
    }
    return result;
  }

  // The element the mark follows: the Name field's validation area (core's check messages), else
  // the field's setting-main, else the field itself. The mark is a sibling, never inside the
  // validation area, whose content core replaces.
  function anchorOf(field) {
    var item = field.closest(".jenkins-form-item");
    if (!item) {
      return field;
    }
    var anchor = null;
    for (var i = 0; i < item.children.length; i++) {
      var child = item.children[i];
      if (child.classList.contains("validation-error-area")) {
        return child;
      }
      if (child.classList.contains("setting-main")) {
        anchor = child;
      }
    }
    return anchor || field;
  }

  function addMark(list, field) {
    var mark = document.createElement("div");
    mark.className = "error " + MARK_CLASS;
    mark.textContent = isExportList(list) ? EXPORT_MARK_TEXT : MARK_TEXT;
    var anchor = anchorOf(field);
    anchor.parentNode.insertBefore(mark, anchor.nextSibling);
  }

  function refresh(list) {
    var all = blocks(list);
    var names = [];
    var counts = Object.create(null);
    all.forEach(function (block) {
      var field = block.querySelector(NAME_SELECTOR);
      var name = field ? nameKey(list, field.value || "") : "";
      names.push(name);
      if (name !== "") {
        counts["n:" + name] = (counts["n:" + name] || 0) + 1;
      }
    });
    all.forEach(function (block, index) {
      var field = block.querySelector(NAME_SELECTOR);
      var duplicate = field != null && names[index] !== "" && counts["n:" + names[index]] > 1;
      var marks = block.querySelectorAll("." + MARK_CLASS);
      if (duplicate && marks.length === 0) {
        addMark(list, field);
      } else if (!duplicate) {
        for (var i = 0; i < marks.length; i++) {
          marks[i].remove();
        }
      }
    });
  }

  function setUp(list) {
    if (list.batchControlChannelList) {
      return;
    }
    list.batchControlChannelList = true;
    var container = heteroList(list);
    // A channel added (core inserts the block once its form is loaded) or deleted (core removes
    // the block after its animation) changes the container's children.
    if (container && typeof MutationObserver === "function") {
      new MutationObserver(function () {
        refresh(list);
      }).observe(container, { childList: true });
    }
    refresh(list);
  }

  function listOf(target) {
    return target instanceof Element ? target.closest(LIST_SELECTOR) : null;
  }

  function onNameInput(event) {
    var target = event.target;
    if (!(target instanceof Element) || !target.matches(NAME_SELECTOR)) {
      return;
    }
    var list = listOf(target);
    if (list) {
      refresh(list);
    }
  }

  document.addEventListener("input", onNameInput);
  document.addEventListener("change", onNameInput);

  // Delete: core's own listener on the button marks the block "fade-out" before this one runs
  // (it is on the button, this one on the document), so the other blocks are marked again at once,
  // not only when the block leaves the page.
  document.addEventListener("click", function (event) {
    var target = event.target;
    var button = target instanceof Element ? target.closest(".repeatable-delete") : null;
    var list = button ? listOf(button) : null;
    if (list) {
      refresh(list);
    }
  });

  // The list's own "Add channel" button: the last hetero-list-add of its container (as core picks
  // it), not one of a nested list.
  function addButton(list) {
    var container = heteroList(list);
    if (!container) {
      return null;
    }
    var buttons = container.querySelectorAll("button.hetero-list-add");
    for (var i = buttons.length - 1; i >= 0; i--) {
      if (buttons[i].closest(".hetero-list-container") === container) {
        return buttons[i];
      }
    }
    return null;
  }

  // Core's menu is a tippy.js dropdown on the button (button._tippy); core also sets
  // data-expanded on the button while it is shown.
  function isOpen(button) {
    var tip = button._tippy;
    if (tip && tip.state) {
      return tip.state.isVisible === true;
    }
    return button.getAttribute("data-expanded") === "true";
  }

  function close(button) {
    var tip = button._tippy;
    if (tip && typeof tip.hide === "function") {
      tip.hide();
    } else {
      button.click(); // The button toggles its menu.
    }
  }

  // Capture phase: this runs before core's own Escape handler inside the menu, so the menu is still
  // open here and the focus can be put back whatever had it.
  document.addEventListener(
    "keydown",
    function (event) {
      if (event.key !== "Escape" && event.key !== "Esc") {
        return;
      }
      var lists = document.querySelectorAll(LIST_SELECTOR);
      for (var i = 0; i < lists.length; i++) {
        var button = addButton(lists[i]);
        if (button && isOpen(button)) {
          close(button);
          button.focus();
        }
      }
    },
    true,
  );

  if (window.Behaviour && typeof window.Behaviour.specify === "function") {
    // After core's hetero-list behaviour (-100), on page load and on any part of a page loaded later.
    window.Behaviour.specify(LIST_SELECTOR, "batch-control-channel-list", 0, setUp);
  } else {
    document.addEventListener("DOMContentLoaded", function () {
      Array.prototype.forEach.call(document.querySelectorAll(LIST_SELECTOR), setUp);
    });
  }
})();
