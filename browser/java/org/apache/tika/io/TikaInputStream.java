package org.apache.tika.io;

/** In a page: a stand-in for Tika, which is not compiled in. */
public final class TikaInputStream extends java.io.InputStream {
  public static TikaInputStream get(java.nio.file.Path p) { throw new UnsupportedOperationException("the wiki in a browser reads Markdown, text and HTML: Word files and other documents need the installed wiki"); }
  @Override public int read() { return -1; }
}
