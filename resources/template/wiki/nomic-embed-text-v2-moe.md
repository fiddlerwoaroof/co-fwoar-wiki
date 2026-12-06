# nomic-embed-text-v2-moe

**nomic-embed-text-v2-moe** is a general-purpose multilingual text embedding
model from Nomic AI — the first general-purpose **Mixture-of-Experts (MoE)** text
embedding model, introduced in the paper *Training Sparse Mixture Of Experts Text
Embedding Models* (Nussbaum et al., 2025). It is the model this wiki uses for its
[[semantic-embeddings|semantic embedding layer]].

## Architecture and specifications

- **Mixture of Experts**: 8 experts with **top-2 routing**. Total parameters
  **475M**, of which only **305M** are active during inference — the MoE design
  targets the latency and memory costs that large dense embedders impose on RAG
  pipelines.
- **Embedding dimension**: 768, with **flexible (Matryoshka) dimensions** down to
  256 — vectors can be truncated to the first 256 components (and re-normalized)
  for ~3× storage reduction with minimal quality loss.
- **Maximum sequence length**: **512 tokens**. The tokenizer vocabulary is ~250k
  (a multilingual SentencePiece-style vocabulary).
- **Pooling and normalization**: mean pooling over token embeddings, followed by
  **L2 normalization** (`F.normalize(embeddings, p=2, dim=1)`), so cosine
  similarity reduces to a dot product.
- **Multilingual**: trained across ~100 languages on 1.6B+ pairs.
- **License**: Apache-2.0.

## Task prefixes

The model requires a **task-instruction prefix** prepended to every input. The
model card is explicit: "Please use `search_query: ` before your queries/questions,
and `search_document: ` before your documents." (note the trailing space in each).
This wiki embeds all indexed text with `search_document: ` and embeds live queries
with `search_query: ` — the same convention the Cave
markdown-metadata-generator applies with the sibling `nomic-embed-text-v1.5` model.

## Benchmarks

Reported performance: **BEIR 52.86**, **MIRACL 65.80** (at full 768 dimensions) —
competitive with or ahead of dense models in the same 305M active-parameter class,
and competitive with models roughly twice its size.

## Serving in this wiki

The model is served locally by a **llama.cpp** OpenAI-compatible server
(`nomic-ai/nomic-embed-text-v2-moe-GGUF:q8_0`) exposing `POST /v1/embeddings`,
`POST /tokenize` and `POST /detokenize`. A notable operational detail: llama.cpp **rejects** any input
longer than the 512-token context with HTTP 400 rather than truncating it, so all
indexed text must be chunked to fit — see [[semantic-embeddings]] for how the build
pipeline does this. See also the lexical counterpart, the BM25 full-text
search in the [[viewer]] over `search-index.json`.

## Sources

- source:nomic-embed-text-v2-moe-model-card.md (Hugging Face model card:
  architecture lines, the verbatim prefix instruction, Matryoshka/dimension notes,
  BEIR/MIRACL table, license)
- [[facts#01307834]] (this documentation came with the tool)
