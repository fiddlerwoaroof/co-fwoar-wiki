package wiki.browser.host;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** A page runs no other program: git answers as it does in a directory that is no repository. */
public final class ProcessBuilder {
  private final Map<String, String> environment = new HashMap<>();
  public ProcessBuilder(List<String> command) {}
  public ProcessBuilder(String... command) {}
  public ProcessBuilder directory(File dir) { return this; }
  public ProcessBuilder redirectErrorStream(boolean on) { return this; }
  public Map<String, String> environment() { return environment; }
  public Process start() { return new Refused(); }

  /** What clojure.java.shell starts its programs with. */
  public static Process exec(Runtime runtime, String[] command, String[] env, File dir) { return new Refused(); }

  private static final class Refused extends Process {
    private static InputStream text(String s) { return new ByteArrayInputStream(s.getBytes()); }
    @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
    @Override public InputStream getInputStream() { return text(""); }
    @Override public InputStream getErrorStream() { return text("fatal: not a git repository (a browser has no git)\n"); }
    @Override public int waitFor() { return 128; }
    @Override public boolean waitFor(long time, TimeUnit unit) { return true; }
    @Override public int exitValue() { return 128; }
    @Override public void destroy() {}
  }
}
