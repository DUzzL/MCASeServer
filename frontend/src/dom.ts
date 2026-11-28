// Small DOM helpers. Text is always set via textContent; there is no HTML injection path in this module.

export function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  options: { text?: string; className?: string; attrs?: Record<string, string> } = {},
  ...children: Node[]
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (options.text !== undefined) node.textContent = options.text;
  if (options.className !== undefined) node.className = options.className;
  if (options.attrs !== undefined) {
    for (const [name, value] of Object.entries(options.attrs)) node.setAttribute(name, value);
  }
  node.append(...children);
  return node;
}

export function field(
  label: string,
  input: HTMLInputElement,
): HTMLLabelElement {
  return el("label", { className: "field" }, el("span", { text: label }), input);
}

export function input(type: string, name: string, autocomplete: string, extra: Record<string, string> = {}): HTMLInputElement {
  return el("input", { attrs: { type, name, autocomplete, ...extra } });
}

export function clear(node: Element): void {
  node.replaceChildren();
}

/** A label wrapping any form control (select, range, checkbox ...) with a visible caption. */
export function labelled(label: string, control: HTMLElement, className = "field"): HTMLLabelElement {
  return el("label", { className }, el("span", { text: label }), control);
}

/** A plain button that is never a submit button. */
export function button(text: string, onClick: () => void, extra: Record<string, string> = {}): HTMLButtonElement {
  const node = el("button", { text, attrs: { type: "button", ...extra } });
  node.addEventListener("click", onClick);
  return node;
}
