package org.apache.tika.parser;

/** In a page: a stand-in for Tika, which is not compiled in. */
public final class AutoDetectParser {
  public void parse(org.apache.tika.io.TikaInputStream in, org.apache.tika.sax.ToXMLContentHandler out,
                    org.apache.tika.metadata.Metadata m, ParseContext c) {}
}
