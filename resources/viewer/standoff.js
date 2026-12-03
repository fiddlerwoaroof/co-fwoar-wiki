/* Stand-off annotation anchoring: locate a quoted selection in a rendered
   page and wrap it in <mark class="ann"> elements at view time. Used for
   namespaces whose underlying files must not carry inline [[<ann:id]] markers
   (source: line numbers are citable; wp: is a faithful Wikipedia cache).

   Creation-time occurrence counting and render-time anchoring walk the same
   DOM with the same word-sequence pattern, so the `occurrence` recorded in an
   annotation's frontmatter means the same thing both times. */

/* exported anchorQuote, countOccurrenceForSelection, stripFrontmatter */

/* TreeWalker over text nodes -> { hay, segs } where hay is the concatenation
   of all text node data (no separators) and segs maps hay offsets to nodes. */
function collectTextSegments(rootEl) {
  const walker = document.createTreeWalker(rootEl, NodeFilter.SHOW_TEXT);
  const segs = [];
  let hay = "";
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    segs.push({ node, start: hay.length });
    hay += node.data;
  }
  return { hay, segs };
}

/* Word-sequence pattern: words joined by zero-or-more non-word chars. The
   zero-or-more joiner tolerates block-boundary concatenation (</p><p> leaves
   no separator in hay) and words split across inline elements. */
function quotePattern(quote) {
  const words = quote.match(/[A-Za-z0-9]+/g);
  if (!words) {
    return null;
  }
  const escaped = words.map((w) => w.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"));
  return new RegExp(escaped.join("[^A-Za-z0-9]*"), "g");
}

function findQuoteMatches(hay, quote) {
  const pattern = quotePattern(quote);
  if (!pattern) {
    return [];
  }
  const matches = [];
  for (let m = pattern.exec(hay); m; m = pattern.exec(hay)) {
    matches.push({ start: m.index, end: m.index + m[0].length });
    if (m[0].length === 0) {
      pattern.lastIndex++;
    } // safety; words make this unreachable
  }
  return matches;
}

/* Wrap the nth (1-based) rendered occurrence of `quote` inside rootEl with
   <mark class="ann" data-ann=id>. A match crossing node/element boundaries
   yields one mark per intersected text-node slice (annotation cards dedup by
   id and margin layout uses the first mark). Returns true if anchored. */
function anchorQuote(rootEl, id, quote, occurrence) {
  const { hay, segs } = collectTextSegments(rootEl);
  const match = findQuoteMatches(hay, quote)[(occurrence || 1) - 1];
  if (!match) {
    return false;
  }
  const slices = [];
  for (const seg of segs) {
    const segEnd = seg.start + seg.node.data.length;
    const from = Math.max(match.start, seg.start) - seg.start;
    const to = Math.min(match.end, segEnd) - seg.start;
    if (from < to) {
      slices.push({ node: seg.node, from, to });
    }
  }
  /* reverse document order: splitText invalidates offsets after the split */
  for (const { node, from, to } of slices.reverse()) {
    if (to < node.data.length) {
      node.splitText(to);
    }
    const middle = from > 0 ? node.splitText(from) : node;
    const mark = document.createElement("mark");
    mark.className = "ann";
    mark.dataset.ann = id;
    middle.parentNode.replaceChild(mark, middle);
    mark.appendChild(middle);
  }
  return true;
}

/* Which rendered occurrence of `quote` does this selection Range start in?
   Falls back to 1 if the range can't be located (e.g. bookkeeping drift). */
function countOccurrenceForSelection(rootEl, quote, range) {
  const { hay, segs } = collectTextSegments(rootEl);
  const seg = segs.find((s) => s.node === range.startContainer);
  if (!seg) {
    return 1;
  }
  const offset = seg.start + range.startOffset;
  const matches = findQuoteMatches(hay, quote);
  const i = matches.findIndex((m) => offset < m.end);
  return i === -1 ? 1 : i + 1;
}

/* annotations/<id>.md = optional YAML frontmatter (anchors) + note body;
   the viewer only ever shows/edits the body (anchors ship via the index). */
function stripFrontmatter(raw) {
  return raw.replace(/^---\n[\s\S]*?\n---\n/, "");
}
