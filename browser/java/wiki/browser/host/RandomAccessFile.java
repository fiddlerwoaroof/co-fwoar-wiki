package wiki.browser.host;

import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** A file read and written at a place in it. One opened only to lock it is never made. */
public final class RandomAccessFile implements AutoCloseable {
  private final File file;
  private long at = 0;
  public RandomAccessFile(File file, String mode) throws IOException {
    if (mode.equals("r") && !file.isFile()) throw new FileNotFoundException(file + " (No such file or directory)");
    this.file = file;
  }
  public FileChannel getChannel() { return new FileChannel(); }
  public long length() { return file.length(); }
  public void seek(long to) { at = to; }
  private byte[] bytes() throws IOException { return file.exists() ? Files.readAllBytes(file.toPath()) : new byte[0]; }
  public int read() throws IOException {
    byte[] all = bytes();
    return at < all.length ? all[(int) at++] & 0xff : -1;
  }
  public void readFully(byte[] into) throws IOException {
    byte[] all = bytes();
    if (at + into.length > all.length) throw new EOFException();
    System.arraycopy(all, (int) at, into, 0, into.length);
    at += into.length;
  }
  public void write(byte[] from) throws IOException {
    if (at == length()) {
      Files.write(file.toPath(), from, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } else {
      byte[] all = bytes();
      all = Arrays.copyOf(all, (int) Math.max(all.length, at + from.length));
      System.arraycopy(from, 0, all, (int) at, from.length);
      Files.write(file.toPath(), all);
    }
    at += from.length;
  }
  @Override public void close() {}
}
