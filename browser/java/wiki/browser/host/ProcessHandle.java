package wiki.browser.host;

import java.util.Optional;

/** The program's own process, the only one there is: a number of its own each time it is started. */
public interface ProcessHandle {
  long pid();
  boolean isAlive();

  static ProcessHandle current() { return Self.IT; }
  static Optional<ProcessHandle> of(long pid) { return pid == Self.IT.pid() ? Optional.of(Self.IT) : Optional.empty(); }

  final class Self implements ProcessHandle {
    static final Self IT = new Self();
    private long pid;
    @Override public long pid() {
      if (pid == 0) { pid = System.currentTimeMillis(); }
      return pid;
    }
    @Override public boolean isAlive() { return true; }
  }
}
