package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;

/**
 * Decodes PDF stream data into a counter that keeps none of it, with PDFBox's own filters run one
 * at a time. PDFBox's {@code COSStream.createInputStream()} would decode the whole stream into
 * memory first. A filter chain's intermediate stage is held for the next filter, and is refused past
 * the limit the caller gives.
 */
final class PdfStreams {

  /** The filters text can be compressed with. */
  static final Map<String, COSName> TEXT_FILTERS =
      Map.ofEntries(
          Map.entry("FlateDecode", COSName.FLATE_DECODE),
          Map.entry("Fl", COSName.FLATE_DECODE_ABBREVIATION),
          Map.entry("LZWDecode", COSName.LZW_DECODE),
          Map.entry("LZW", COSName.LZW_DECODE_ABBREVIATION),
          Map.entry("ASCIIHexDecode", COSName.ASCII_HEX_DECODE),
          Map.entry("AHx", COSName.ASCII_HEX_DECODE_ABBREVIATION),
          Map.entry("ASCII85Decode", COSName.ASCII85_DECODE),
          Map.entry("A85", COSName.ASCII85_DECODE_ABBREVIATION),
          Map.entry("RunLengthDecode", COSName.RUN_LENGTH_DECODE),
          Map.entry("RL", COSName.RUN_LENGTH_DECODE_ABBREVIATION),
          Map.entry("Crypt", COSName.CRYPT));

  /** Image codecs: text extraction never decodes a stream compressed with one. */
  static final Set<String> IMAGE_FILTERS =
      Set.of("DCTDecode", "DCT", "JPXDecode", "JBIG2Decode", "CCITTFaxDecode", "CCF");

  private PdfStreams() {}

  /** True when any of a stream's {@code /Filter} names is an image codec. */
  static boolean hasImageFilter(COSBase named) {
    for (COSName name : names(named)) {
      if (IMAGE_FILTERS.contains(name.getName())) {
        return true;
      }
    }
    return false;
  }

  /**
   * A stream's filters as PDFBox applies them, each once.
   *
   * @throws IOException when one is not a text filter, which PDFBox could not run as text either
   */
  static List<Filter> filters(COSBase named) throws IOException {
    Set<Filter> filters = new LinkedHashSet<>();
    for (COSName name : names(named)) {
      if (!TEXT_FILTERS.containsKey(name.getName())) {
        throw new IOException("not a text filter: " + name.getName());
      }
      filters.add(FilterFactory.INSTANCE.getFilter(name));
    }
    return List.copyOf(filters);
  }

  /**
   * The text filters PDFBox runs before the first image codec in a stream's chain, each once. All of
   * them run in full whatever follows, so their output is what to measure; an image codec first
   * leaves nothing to measure.
   *
   * @throws IOException when one of them is no filter PDFBox knows, so it decodes nothing either
   */
  static List<Filter> beforeImageCodec(COSBase named) throws IOException {
    Set<Filter> filters = new LinkedHashSet<>();
    for (COSName name : names(named)) {
      if (IMAGE_FILTERS.contains(name.getName())) {
        break;
      }
      if (!TEXT_FILTERS.containsKey(name.getName())) {
        throw new IOException("not a text filter: " + name.getName());
      }
      filters.add(FilterFactory.INSTANCE.getFilter(name));
    }
    return List.copyOf(filters);
  }

  private static List<COSName> names(COSBase named) {
    List<COSName> names = new ArrayList<>();
    if (named instanceof COSName name) {
      names.add(name);
    } else if (named instanceof COSArray array) {
      for (int i = 0; i < array.size(); i++) {
        if (array.getObject(i) instanceof COSName name) {
          names.add(name);
        }
      }
    }
    return names;
  }

  /**
   * Runs {@code filters} over {@code raw} into {@code sink}. {@code parameters} is the stream's
   * dictionary, where each filter finds its {@code /DecodeParms}. Data that fails to decode is
   * counted up to the failure, since PDFBox meets the same failure.
   */
  static void decode(InputStream raw, List<Filter> filters, COSDictionary parameters, OutputStream sink, long maxHeld) {
    try {
      InputStream in = raw;
      for (int i = 0; i < filters.size(); i++) {
        if (i == filters.size() - 1) {
          filters.get(i).decode(in, sink, parameters, i);
          return;
        }
        Held held = new Held(maxHeld);
        filters.get(i).decode(in, held, parameters, i);
        in = held.toInputStream();
      }
      in.transferTo(sink);
    } catch (IOException e) {
      // Broken data: what decoded is counted, and parsing meets the same failure.
    }
  }

  /** Stops a long read once its thread is interrupted; the interrupt stays set for the caller. */
  static void checkInterrupted() {
    if (Thread.currentThread().isInterrupted()) {
      throw new UnreadableDocumentException("reading the file was stopped");
    }
  }

  /** Counts what is written to it, keeps none of it, and refuses past a limit. */
  static class Counter extends OutputStream {
    private final long max;
    private long count;

    Counter(long max) {
      this.max = max;
    }

    long count() {
      return count;
    }

    /** Called with each write's size, after this counter's own limit is checked. */
    void charged(int bytes) {}

    @Override
    public void write(int b) {
      write(null, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) {
      count += len;
      if (count > max) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
      }
      checkInterrupted();
      charged(len);
    }
  }

  /** One stage of a filter chain, held for the next and refused past a limit. */
  private static final class Held extends ByteArrayOutputStream {
    private final long max;

    Held(long max) {
      this.max = max;
    }

    @Override
    public synchronized void write(int b) {
      check(1);
      super.write(b);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
      check(len);
      super.write(b, off, len);
    }

    private void check(int more) {
      if ((long) count + more > max) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
      }
    }

    InputStream toInputStream() {
      return new ByteArrayInputStream(buf, 0, count);
    }
  }
}
