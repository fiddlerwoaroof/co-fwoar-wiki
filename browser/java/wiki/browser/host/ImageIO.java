package wiki.browser.host;

import java.awt.image.BufferedImage;
import java.awt.image.RenderedImage;
import java.io.File;
import java.io.OutputStream;

/** An image is given to a model as it is: a page has no javax.imageio to scale it with. */
public final class ImageIO {
  public static BufferedImage read(File f) { return null; }
  public static boolean write(RenderedImage image, String format, File f) { throw new UnsupportedOperationException(); }
  public static boolean write(RenderedImage image, String format, OutputStream out) { throw new UnsupportedOperationException(); }
}
