package wiki.browser.host;

/** A lock on a file, which nobody else can hold: a page's files are one engine's. */
public final class FileLock implements AutoCloseable {
  public void release() {}
  @Override public void close() {}
  public boolean isValid() { return true; }
}
