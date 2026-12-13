// "Personal context", the text that shapes how the AI categorizes. The app has it under AI categorization.
import { state, save } from "./store.js";
import { el, icon, button } from "./dom.js";

// Unsaved text, kept while the user is on another screen; null shows what is saved.
let draft = null;
let busy = false;
let parts = null;

export const reset = () => {
  draft = null;
  busy = false;
};

const dirty = () => draft !== null && draft.trim() !== state.knowledge;

addEventListener("beforeunload", (event) => dirty() && event.preventDefault());

export function render(into) {
  const field = el("textarea", {
    rows: 8,
    placeholder: "Job, household, shops you use",
    "aria-describedby": "context-about",
    "aria-label": "Personal context",
    value: draft ?? state.knowledge,
    oninput: () => {
      draft = field.value;
      parts.note.textContent = parts.problem.textContent = "";
      buttons();
    },
  });
  const discard = button("text", null, () => ((draft = null), update()), "Discard changes");
  const confirmed = el("button", { type: "submit", class: "filled" }, "Save");
  const note = el("p", { class: "label", role: "status" });
  const problem = el("p", { class: "error", role: "alert" });
  parts = { field, discard, confirmed, note, problem };
  into.replaceChildren(
    el("header", { class: "title" }, el("a", { class: "icon-button", href: "#settings", "aria-label": "Back to Settings" }, icon("arrow_back")), el("h1", {}, "Personal context")),
    el(
      "section",
      { class: "block" },
      el("p", { id: "context-about", class: "label" }, "Shapes how the AI categorizes your payments"),
      el("form", { onsubmit: submit }, field, problem, note, el("div", { class: "actions" }, discard, confirmed)),
    ),
  );
  buttons();
}

export function update() {
  if (!parts?.field.isConnected) return;
  const shown = draft ?? state.knowledge;
  if (parts.field.value !== shown) parts.field.value = shown;
  buttons();
}

function buttons() {
  parts.field.disabled = busy || !state.loaded;
  parts.confirmed.disabled = busy || !state.loaded || !dirty();
  parts.discard.hidden = busy || !dirty();
}

async function submit(event) {
  event.preventDefault();
  if (busy || !dirty()) return;
  busy = true;
  parts.note.textContent = parts.problem.textContent = "";
  buttons();
  try {
    await save("knowledge", "", draft);
    draft = null;
    parts.note.textContent = "Saved";
  } catch (error) {
    parts.problem.textContent = `Couldn’t save. ${error.message}`;
  } finally {
    busy = false;
    update();
  }
}
