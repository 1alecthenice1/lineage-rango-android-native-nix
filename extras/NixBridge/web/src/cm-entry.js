// CodeMirror for the Workstation screen, bundled into assets/ws/cm.js by
// steps/workstation-web.sh (esbuild, IIFE). app.js only uses window.WSCM:
//   WSCM.editor(parent, {text, path, readOnly, onChange}) → {getText, setText, selection, focus, destroy}
//   WSCM.diff(parent, {before, after, path, sideBySide})  → {destroy}
import { EditorState, Compartment } from "@codemirror/state";
import { EditorView, keymap, lineNumbers, highlightActiveLine, highlightActiveLineGutter,
         drawSelection, highlightSpecialChars } from "@codemirror/view";
import { defaultKeymap, history, historyKeymap, indentWithTab } from "@codemirror/commands";
import { searchKeymap, highlightSelectionMatches } from "@codemirror/search";
import { HighlightStyle, syntaxHighlighting, indentOnInput, bracketMatching, foldGutter,
         StreamLanguage } from "@codemirror/language";
import { tags as t } from "@lezer/highlight";
import { MergeView, unifiedMergeView } from "@codemirror/merge";
import { javascript } from "@codemirror/lang-javascript";
import { python } from "@codemirror/lang-python";
import { markdown } from "@codemirror/lang-markdown";
import { json } from "@codemirror/lang-json";
import { java } from "@codemirror/lang-java";
import { cpp } from "@codemirror/lang-cpp";
import { css } from "@codemirror/lang-css";
import { html } from "@codemirror/lang-html";
import { nix } from "@replit/codemirror-lang-nix";
import { shell } from "@codemirror/legacy-modes/mode/shell";
import { yaml } from "@codemirror/legacy-modes/mode/yaml";
import { toml } from "@codemirror/legacy-modes/mode/toml";
import { diff } from "@codemirror/legacy-modes/mode/diff";

// Everforest dark, matching the page and the terminal setup
const C = { bg: "#272e33", bg1: "#2e383c", bg2: "#374145", bg3: "#414b50", fg: "#d3c6aa",
  dim: "#859289", red: "#e67e80", orange: "#e69875", yellow: "#dbbc7f", green: "#a7c080",
  aqua: "#83c092", blue: "#7fbbb3", purple: "#d699b6" };
const theme = EditorView.theme({
  "&": { color: C.fg, backgroundColor: C.bg, fontSize: "14px", height: "100%" },
  ".cm-content": { caretColor: C.green, fontFamily: "ui-monospace, 'JetBrains Mono', 'Roboto Mono', monospace" },
  ".cm-cursor, .cm-dropCursor": { borderLeftColor: C.green, borderLeftWidth: "2px" },
  "&.cm-focused .cm-selectionBackground, .cm-selectionBackground, ::selection": { backgroundColor: "#4c5a5f" },
  ".cm-gutters": { backgroundColor: C.bg1, color: C.dim, border: "none" },
  ".cm-activeLine": { backgroundColor: "#2b3338" },
  ".cm-activeLineGutter": { backgroundColor: C.bg2 },
  ".cm-scroller": { overflow: "auto", lineHeight: "1.45" },
  // merge view
  ".cm-changedLine, .cm-insertedLine": { backgroundColor: "#3c4841" },
  ".cm-deletedChunk, .cm-deletedLine": { backgroundColor: "#4c3743" },
  ".cm-changedText": { background: "#5a6b4f" },
  ".cm-deletedText": { background: "#6b4652" },
  ".cm-merge-revert": { display: "none" },
}, { dark: true });
const highlight = HighlightStyle.define([
  { tag: [t.keyword, t.controlKeyword, t.moduleKeyword], color: C.red },
  { tag: [t.string, t.special(t.string), t.regexp], color: C.aqua },
  { tag: [t.number, t.bool, t.null, t.atom], color: C.purple },
  { tag: [t.comment, t.lineComment, t.blockComment], color: C.dim, fontStyle: "italic" },
  { tag: [t.function(t.variableName), t.function(t.propertyName)], color: C.green },
  { tag: [t.typeName, t.className, t.namespace], color: C.yellow },
  { tag: [t.propertyName, t.attributeName], color: C.blue },
  { tag: [t.operator, t.punctuation], color: C.orange },
  { tag: [t.heading], color: C.green, fontWeight: "bold" },
  { tag: [t.link, t.url], color: C.blue, textDecoration: "underline" },
  { tag: [t.inserted], color: C.green },
  { tag: [t.deleted], color: C.red },
  { tag: [t.meta, t.processingInstruction], color: C.dim },
]);

function language(path) {
  const name = (path || "").split("/").pop().toLowerCase();
  const ext = name.includes(".") ? name.split(".").pop() : "";
  switch (ext) {
    case "js": case "mjs": case "cjs": return javascript();
    case "ts": case "tsx": return javascript({ typescript: true, jsx: ext === "tsx" });
    case "jsx": return javascript({ jsx: true });
    case "py": return python();
    case "md": return markdown();
    case "json": case "jsonc": case "lock": return json();
    case "java": case "kt": return java();
    case "c": case "h": case "cc": case "cpp": case "hpp": return cpp();
    case "css": return css();
    case "html": case "htm": case "xml": return html();
    case "nix": return nix();
    case "sh": case "bash": return StreamLanguage.define(shell);
    case "yaml": case "yml": return StreamLanguage.define(yaml);
    case "toml": return StreamLanguage.define(toml);
    case "diff": case "patch": return StreamLanguage.define(diff);
  }
  if (["makefile", ".bashrc", ".profile", ".bash_profile"].includes(name)) return StreamLanguage.define(shell);
  return [];
}

function base(path, readOnly) {
  return [
    lineNumbers(), highlightActiveLineGutter(), highlightSpecialChars(), history(), foldGutter(),
    drawSelection(), indentOnInput(), bracketMatching(), highlightActiveLine(), highlightSelectionMatches(),
    syntaxHighlighting(highlight), theme, EditorView.lineWrapping, language(path),
    keymap.of([...defaultKeymap, ...historyKeymap, ...searchKeymap, indentWithTab]),
    EditorState.readOnly.of(!!readOnly), EditorView.editable.of(!readOnly),
    // the on-screen keyboard: no autocorrect/autocapitalise inside code
    EditorView.contentAttributes.of({ autocorrect: "off", autocapitalize: "off", spellcheck: "false" }),
  ];
}

function editor(parent, { text = "", path = "", readOnly = false, onChange } = {}) {
  const ro = new Compartment();
  const view = new EditorView({
    parent,
    state: EditorState.create({ doc: text, extensions: [
      base(path, false), ro.of([EditorState.readOnly.of(!!readOnly), EditorView.editable.of(!readOnly)]),
      EditorView.updateListener.of((u) => { if (u.docChanged && onChange) onChange(); }),
    ] }),
  });
  return {
    view,
    getText: () => view.state.doc.toString(),
    setText: (s) => view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert: s } }),
    setReadOnly: (r) => view.dispatch({ effects: ro.reconfigure([EditorState.readOnly.of(r), EditorView.editable.of(!r)]) }),
    // the selected lines (or the cursor line), for "send to Claude"
    selection: () => {
      const s = view.state, r = s.selection.main;
      const a = s.doc.lineAt(r.from).number, b = s.doc.lineAt(r.to).number;
      return { text: r.empty ? "" : s.sliceDoc(r.from, r.to), from_line: a, to_line: b };
    },
    focus: () => view.focus(),
    destroy: () => view.destroy(),
  };
}

function diffView(parent, { before = "", after = "", path = "", sideBySide = true } = {}) {
  if (sideBySide) {
    const mv = new MergeView({
      parent, collapseUnchanged: { margin: 3, minSize: 6 }, highlightChanges: true, gutter: true,
      a: { doc: before, extensions: base(path, true) },
      b: { doc: after, extensions: base(path, true) },
    });
    return { destroy: () => mv.destroy() };
  }
  const v = new EditorView({
    parent,
    state: EditorState.create({ doc: after, extensions: [
      base(path, true),
      unifiedMergeView({ original: before, mergeControls: false, collapseUnchanged: { margin: 3, minSize: 6 } }),
    ] }),
  });
  return { destroy: () => v.destroy() };
}

window.WSCM = { editor, diff: diffView };
