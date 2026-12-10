for (const form of document.querySelectorAll("form[data-confirm-message]")) {
  form.addEventListener("submit", (event) => {
    const promptText = form.dataset.confirmMessage;
    if (promptText && !window.confirm(promptText)) {
      event.preventDefault();
    }
  });
}

const notice = document.querySelector("#toast-region .toast");
if (notice) {
  window.setTimeout(() => notice.remove(), 4300);
}
