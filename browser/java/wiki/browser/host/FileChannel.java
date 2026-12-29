package wiki.browser.host;

import java.nio.file.OpenOption;
import java.nio.file.Path;

/** The program opens a channel only to lock its file. */
public final class FileChannel implements AutoCloseable {
  public static FileChannel open(Path path, OpenOption... options) { return new FileChannel(); }
  public FileLock lock() { return new FileLock(); }
  public FileLock tryLock() { return new FileLock(); }
  /** (a page's files are kept by the page: there is no disk to wait for) */
  public void force(boolean metadata) {}
  @Override public void close() {}
}
