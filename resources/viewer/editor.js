/* CodeMirror 6 markdown editor for the viewer — a native ES module, resolved
   through the import map in index.html (no bundler). app.js (a classic script)
   drives it via the window.WikiEditor hook installed at the bottom.

   It edits the literal markdown source (so saves never reformat the file) and
   highlights [[wikilinks]] and [[<ann:…]] annotation markers so the operator
   can see — and avoid clobbering — the load-bearing annotation spans. */

import { EditorState } from "@codemirror/state";
import {
  EditorView,
  keymap,
  lineNumbers,
  highlightActiveLine,
  highlightActiveLineGutter,
  highlightSpecialChars,
  drawSelection,
  rectangularSelection,
  crosshairCursor,
  Decoration,
  ViewPlugin,
  MatchDecorator,
} from "@codemirror/view";
import {
  defaultKeymap,
  history,
  historyKeymap,
  indentWithTab,
} from "@codemirror/commands";
import {
  syntaxHighlighting,
  defaultHighlightStyle,
  bracketMatching,
  indentOnInput,
  foldGutter,
  foldKeymap,
} from "@codemirror/language";
import { markdown, markdownLanguage } from "@codemirror/lang-markdown";

/* Highlight [[…]] tokens: annotation markers ([[<ann:id]]/[[>ann:id]]) get their
   own class so they read as structural, not editable prose. */
const annMark = Decoration.mark({ class: "cm-annmarker" });
const wlMark = Decoration.mark({ class: "cm-wikilink" });
const wikilinkMatcher = new MatchDecorator({
  regexp: /\[\[[^\]\n]*\]\]/g,
  decoration: (m) => (/^\[\[[<>]ann:/.test(m[0]) ? annMark : wlMark),
});
const wikilinkHighlighter = ViewPlugin.fromClass(
  class {
    constructor(view) {
      this.decorations = wikilinkMatcher.createDeco(view);
    }
    update(u) {
      this.decorations = wikilinkMatcher.updateDeco(u, this.decorations);
    }
  },
  { decorations: (v) => v.decorations },
);

/* Chrome the page CSS can't reach lives here; everything else is in style.css. */
const baseTheme = EditorView.theme({
  "&": { height: "100%", fontSize: "0.82rem" },
  ".cm-scroller": {
    fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
    lineHeight: "1.6",
  },
  ".cm-content": { padding: "0.7rem 0" },
});

function open({ mount, doc, onSave, onCancel }) {
  const intercept = keymap.of([
    { key: "Mod-s", preventDefault: true, run: () => (onSave?.(), true) },
    { key: "Escape", run: () => (onCancel?.(), true) },
  ]);
  const view = new EditorView({
    parent: mount,
    state: EditorState.create({
      doc: doc || "",
      extensions: [
        lineNumbers(),
        highlightActiveLineGutter(),
        highlightSpecialChars(),
        history(),
        foldGutter(),
        drawSelection(),
        EditorState.allowMultipleSelections.of(true),
        indentOnInput(),
        bracketMatching(),
        rectangularSelection(),
        crosshairCursor(),
        highlightActiveLine(),
        EditorView.lineWrapping,
        markdown({ base: markdownLanguage }),
        syntaxHighlighting(defaultHighlightStyle, { fallback: true }),
        wikilinkHighlighter,
        baseTheme,
        intercept,
        keymap.of([
          indentWithTab,
          ...defaultKeymap,
          ...historyKeymap,
          ...foldKeymap,
        ]),
      ],
    }),
  });
  view.focus();
  return {
    view,
    getValue: () => view.state.doc.toString(),
    focus: () => view.focus(),
    destroy: () => view.destroy(),
  };
}

window.WikiEditor = { open };
