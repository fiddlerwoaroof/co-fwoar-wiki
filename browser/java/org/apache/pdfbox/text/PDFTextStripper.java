package org.apache.pdfbox.text;

/** In a page: a stand-in for PDFBox, which is not compiled in. */
public final class PDFTextStripper {
  public void setStartPage(int p) {}
  public void setEndPage(int p) {}
  public String getText(org.apache.pdfbox.pdmodel.PDDocument d) { return ""; }
}
