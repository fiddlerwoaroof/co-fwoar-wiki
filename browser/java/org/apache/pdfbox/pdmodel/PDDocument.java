package org.apache.pdfbox.pdmodel;

/** In a page: a stand-in for PDFBox, which is not compiled in. */
public final class PDDocument implements AutoCloseable {
  private PDDocument() {}
  public int getNumberOfPages() { return 0; }
  public PDPage getPage(int i) { return null; }
  @Override public void close() {}
}
