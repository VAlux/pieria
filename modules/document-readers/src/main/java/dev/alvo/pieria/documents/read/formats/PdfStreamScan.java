package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNull;
import org.apache.pdfbox.filter.Filter;

/**
 * Measures what every stream in a PDF decodes to, from the file's bytes, before PDFBox loads it.
 * PDFBox decodes a stream whole into memory wherever it reads one: object streams while it loads
 * the file, ToUnicode CMaps, embedded fonts and XMP metadata while Tika extracts text. A few
 * kilobytes of compressed data can decode to gigabytes.
 *
 * <p>The scan is tolerant and linear in the file. It indexes every {@code N G obj} header. Then
 * it finds every {@code stream} keyword that follows a dictionary's {@code >>} and any whitespace
 * and comments between them, as PDFBox's {@code skipSpaces} reads them. For each keyword it parses
 * the dictionary from the nearest header whose dictionary ends exactly there, trying earlier
 * headers within {@value #MAX_DICTIONARY_BYTES} bytes, since a header can appear inside a string.
 * Only the keys that decide decoding are kept: {@code /Filter}, {@code /DecodeParms},
 * {@code /Length}, {@code /Type}, {@code /Subtype}, {@code /N} and {@code /First}. The data is run
 * through PDFBox's own filters into a counter that keeps nothing. It starts after the keyword. It
 * ends at a direct {@code /Length} that {@code endstream} follows, as PDFBox reads it, or otherwise
 * at the end of the file, so the scan never decodes less than PDFBox would. Work walking back over
 * comments and parsing dictionaries is charged to one budget of four times the file.
 *
 * <p>What is skipped:
 *
 * <ul>
 *   <li>A stream with {@code /Subtype /Image}, unless it has {@code /N} and {@code /First}, because
 *       PDFBox reads an object stream whatever its subtype. Text extraction never decodes an image.
 *       A CMap or font program claiming to be an image is measured after loading by
 *       {@link PdfReader}, which reaches it through the fonts that use it.
 *   <li>Image codecs. Only the filters before the first image codec in a chain run, because they
 *       run in full whatever follows, so an image codec first leaves nothing to measure.
 *   <li>Unfiltered streams, which are no larger than the file.
 * </ul>
 *
 * <p>A stream is refused past {@link ReadLimits#maxDecodedBytes()}, an object stream past
 * {@value #MAX_OBJECT_STREAM_BYTES} bytes, and the file past {@link ReadLimits#maxTotalBytes()}
 * decoded in all. These are refused as unreadable, because what PDFBox would decode can't be
 * known:
 *
 * <ul>
 *   <li>a {@code stream} keyword whose dictionary can't be found;
 *   <li>an indirect {@code /Filter} that can't be resolved from the bytes, for example one stored in
 *       an object stream;
 *   <li>an indirect {@code /Filter} or {@code /DecodeParms} defined more than once.
 * </ul>
 *
 * <p>An encrypted file's streams decode to nothing here, because the scan can't decrypt them.
 * {@link PdfReader} measures those after loading, except its object streams, which PDFBox decrypts
 * and decodes while it loads the file, before any check can run.
 */
final class PdfStreamScan {

  /**
   * An object stream's parsed objects cost PDFBox about 15 to 25 bytes of heap per decoded byte:
   * 4 MB of dense object stream parses in a 128 MB heap and 8.7 MB needs more. Real object streams
   * hold a hundred or so objects.
   */
  static final long MAX_OBJECT_STREAM_BYTES = 8L << 20;

  /** The furthest a stream dictionary's header may be from its {@code stream} keyword. */
  static final int MAX_DICTIONARY_BYTES = 1 << 20;

  private static final int MAX_NESTING = 64;
  private static final int MAX_KEPT_VALUES = 1_000;
  private static final int MAX_NAME_CHARS = 127;
  private static final String UNREADABLE = "the file could not be read";
  private static final Set<String> KEPT_KEYS =
      Set.of("Filter", "DecodeParms", "DP", "Length", "Type", "Subtype", "N", "First");
  private static final Set<String> DECODE_PARAMETERS =
      Set.of("Predictor", "Colors", "BitsPerComponent", "Columns", "EarlyChange");

  private final byte[] pdf;
  private final ReadLimits limits;
  private int[] headerAt = new int[64];
  private int[] headerNumber = new int[64];
  private int headers;
  private long[] byNumber;
  private long parsed;
  private long total;
  private int pos;
  private int kept;

  private PdfStreamScan(byte[] pdf, ReadLimits limits) {
    this.pdf = pdf;
    this.limits = limits;
  }

  /**
   * Refuses a PDF with a stream that decodes beyond the limits.
   *
   * @throws UnreadableDocumentException when a stream is too large or cannot be measured
   */
  static void check(byte[] pdf, ReadLimits limits) {
    new PdfStreamScan(pdf, limits).scan();
  }

  private void scan() {
    indexHeaders();
    for (int at = indexOf(STREAM, 0); at >= 0; at = indexOf(STREAM, at + STREAM.length)) {
      PdfStreams.checkInterrupted();
      if (isKeyword(at)) {
        measure(at, dictionary(at));
      }
    }
  }

  private static final byte[] STREAM = bytes("stream");

  /**
   * {@code stream} not part of {@code endstream}, after a dictionary's {@code >>} and any whitespace
   * and comments, as PDFBox's {@code skipSpaces} reads them. Walking back over a comment, a line
   * holding a {@code %} is cut at its first one. Each step back is charged to the parse budget, so
   * a file of comments cannot make this quadratic.
   */
  private boolean isKeyword(int at) {
    if (at >= 3 && pdf[at - 3] == 'e' && pdf[at - 2] == 'n' && pdf[at - 1] == 'd') {
      return false;
    }
    int end = at + STREAM.length;
    if (end < pdf.length && !isWhitespace(pdf[end]) && !isDelimiter(pdf[end])) {
      return false;
    }
    int before = at - 1;
    while (true) {
      int from = before;
      while (before >= 0 && isWhitespace(pdf[before])) {
        before--;
      }
      if (before >= 1 && pdf[before] == '>' && pdf[before - 1] == '>') {
        charge(from - before);
        return true;
      }
      int lineStart = before;
      while (lineStart >= 0 && pdf[lineStart] != '\n' && pdf[lineStart] != '\r') {
        lineStart--;
      }
      int comment = indexOf((byte) '%', lineStart + 1, before + 1);
      charge(from - lineStart);
      if (before < 0 || comment < 0) {
        return false;
      }
      before = comment - 1;
    }
  }

  private void charge(long bytes) {
    parsed += bytes;
    if (parsed > 4L * pdf.length + MAX_DICTIONARY_BYTES) {
      throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
    }
  }

  // ---- object headers ----

  /** Every {@code N G obj}, in file order. */
  private void indexHeaders() {
    for (int at = indexOf(OBJ, 0); at >= 0; at = indexOf(OBJ, at + OBJ.length)) {
      int after = at + OBJ.length;
      if (after < pdf.length && !isWhitespace(pdf[after]) && !isDelimiter(pdf[after])) {
        continue;
      }
      int i = at - 1;
      int spaces = skipBack(i);
      if (spaces == i) {
        continue;
      }
      int genEnd = spaces;
      i = digitsBack(genEnd);
      if (i == genEnd || genEnd - i > 5) {
        continue;
      }
      int numEnd = skipBack(i);
      if (numEnd == i) {
        continue;
      }
      int numStart = digitsBack(numEnd);
      if (numStart == numEnd || numEnd - numStart > 10) {
        continue;
      }
      if (numStart >= 0 && !isWhitespace(pdf[numStart]) && !isDelimiter(pdf[numStart])) {
        continue;
      }
      long number = Long.parseLong(new String(pdf, numStart + 1, numEnd - numStart, StandardCharsets.ISO_8859_1));
      if (number > Integer.MAX_VALUE) {
        continue;
      }
      addHeader(after, (int) number);
    }
    byNumber = new long[headers];
    for (int h = 0; h < headers; h++) {
      byNumber[h] = ((long) headerNumber[h] << 32) | h;
    }
    Arrays.sort(byNumber);
  }

  private static final byte[] OBJ = bytes("obj");

  private void addHeader(int at, int number) {
    if (headers == headerAt.length) {
      headerAt = Arrays.copyOf(headerAt, headers * 2);
      headerNumber = Arrays.copyOf(headerNumber, headers * 2);
    }
    headerAt[headers] = at;
    headerNumber[headers] = number;
    headers++;
  }

  private int skipBack(int i) {
    while (i >= 0 && isWhitespace(pdf[i])) {
      i--;
    }
    return i;
  }

  private int digitsBack(int i) {
    while (i >= 0 && pdf[i] >= '0' && pdf[i] <= '9') {
      i--;
    }
    return i;
  }

  /** The headers defining object {@code number}, in file order. */
  private List<Integer> definitions(int number) {
    int i = Arrays.binarySearch(byNumber, (long) number << 32);
    if (i < 0) {
      i = -i - 1;
    }
    List<Integer> found = new ArrayList<>();
    for (; i < byNumber.length && (int) (byNumber[i] >>> 32) == number; i++) {
      found.add(headerAt[(int) byNumber[i]]);
    }
    return found;
  }

  // ---- stream dictionaries ----

  /** The kept keys of the dictionary that ends at the keyword at {@code keyword}. */
  private Map<String, Object> dictionary(int keyword) {
    int h = Arrays.binarySearch(headerAt, 0, headers, keyword);
    h = h >= 0 ? h - 1 : -h - 2;
    for (; h >= 0 && keyword - headerAt[h] <= MAX_DICTIONARY_BYTES; h--) {
      Map<String, Object> dictionary = dictionaryAt(headerAt[h], keyword);
      if (dictionary != null) {
        return dictionary;
      }
    }
    throw new UnreadableDocumentException(UNREADABLE);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> dictionaryAt(int start, int keyword) {
    charge(keyword - start);
    pos = start;
    kept = 0;
    try {
      skipSpace(keyword);
      if (!startsWith("<<", keyword)) {
        return null;
      }
      Object dictionary = value(0, true, true, keyword);
      skipSpace(keyword);
      return pos == keyword && dictionary instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    } catch (Malformed e) {
      return null;
    }
  }

  /** A value parsed from {@link #pos}, kept when {@code keep}; at the top, only the kept keys. */
  private Object value(int depth, boolean keep, boolean top, int end) {
    if (depth > MAX_NESTING) {
      throw new Malformed();
    }
    skipSpace(end);
    if (pos >= end) {
      throw new Malformed();
    }
    keep = keep && kept++ < MAX_KEPT_VALUES;
    byte c = pdf[pos];
    if (c == '<' && pos + 1 < end && pdf[pos + 1] == '<') {
      pos += 2;
      Map<String, Object> map = keep ? new LinkedHashMap<>() : null;
      while (true) {
        skipSpace(end);
        if (startsWith(">>", end)) {
          pos += 2;
          return map;
        }
        if (pos >= end) {
          throw new Malformed();
        }
        if (pdf[pos] != '/') {
          value(depth + 1, false, false, end);
          continue;
        }
        String key = name(end);
        boolean keepValue = keep && key != null && (!top || KEPT_KEYS.contains(key));
        skipSpace(end);
        if (startsWith(">>", end)) {
          continue;
        }
        Object v = value(depth + 1, keepValue, false, end);
        if (keepValue && v != null) {
          map.put(key, v);
        }
      }
    }
    if (c == '<') {
      int close = indexOf((byte) '>', pos + 1, end);
      if (close < 0) {
        throw new Malformed();
      }
      pos = close + 1;
      return null;
    }
    if (c == '(') {
      literal(end);
      return null;
    }
    if (c == '[') {
      pos++;
      List<Object> list = keep ? new ArrayList<>() : null;
      while (true) {
        skipSpace(end);
        if (pos < end && pdf[pos] == ']') {
          pos++;
          return list;
        }
        if (startsWith(">>", end)) {
          return list;
        }
        Object v = value(depth + 1, keep, false, end);
        if (keep) {
          list.add(v == null ? COSNull.NULL : v);
        }
      }
    }
    if (c == '/') {
      String name = name(end);
      return keep && name != null ? new Name(name) : null;
    }
    if (c == ']' || c == '>' || c == ')' || c == '{' || c == '}') {
      pos++;
      return null;
    }
    if ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.') {
      return number(end, keep);
    }
    while (pos < end && !isWhitespace(pdf[pos]) && !isDelimiter(pdf[pos])) {
      pos++;
    }
    return null;
  }

  /** A number, or {@code N G R} as a {@link Ref}. */
  private Object number(int end, boolean keep) {
    int start = pos;
    pos++;
    while (pos < end && ((pdf[pos] >= '0' && pdf[pos] <= '9') || pdf[pos] == '.')) {
      pos++;
    }
    Long whole = parseLong(start, pos);
    if (whole != null) {
      int after = pos;
      int i = after;
      while (i < end && isWhitespace(pdf[i])) {
        i++;
      }
      int genStart = i;
      while (i < end && pdf[i] >= '0' && pdf[i] <= '9') {
        i++;
      }
      if (i > genStart && i > after) {
        int j = i;
        while (j < end && isWhitespace(pdf[j])) {
          j++;
        }
        if (j > i && j < end && pdf[j] == 'R' && (j + 1 >= end || isWhitespace(pdf[j + 1]) || isDelimiter(pdf[j + 1]))) {
          pos = j + 1;
          return keep && whole <= Integer.MAX_VALUE ? new Ref((int) (long) whole) : null;
        }
      }
    }
    return keep ? whole : null;
  }

  private Long parseLong(int start, int end) {
    if (end - start > 18) {
      return null;
    }
    try {
      return Long.parseLong(new String(pdf, start, end - start, StandardCharsets.ISO_8859_1));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** A name, decoded, or null when it is too long to be one this scan keeps. */
  private String name(int end) {
    pos++;
    StringBuilder name = new StringBuilder();
    boolean tooLong = false;
    while (pos < end && !isWhitespace(pdf[pos]) && !isDelimiter(pdf[pos])) {
      int c = pdf[pos] & 0xff;
      if (c == '#' && pos + 2 < end && hex(pdf[pos + 1]) >= 0 && hex(pdf[pos + 2]) >= 0) {
        c = hex(pdf[pos + 1]) * 16 + hex(pdf[pos + 2]);
        pos += 2;
      }
      pos++;
      if (name.length() < MAX_NAME_CHARS) {
        name.append((char) c);
      } else {
        tooLong = true;
      }
    }
    return tooLong ? null : name.toString();
  }

  private void literal(int end) {
    int depth = 0;
    while (pos < end) {
      byte c = pdf[pos++];
      if (c == '\\') {
        pos++;
      } else if (c == '(') {
        depth++;
      } else if (c == ')' && --depth == 0) {
        return;
      }
    }
    throw new Malformed();
  }

  private void skipSpace(int end) {
    while (pos < end) {
      if (isWhitespace(pdf[pos])) {
        pos++;
      } else if (pdf[pos] == '%') {
        while (pos < end && pdf[pos] != '\n' && pdf[pos] != '\r') {
          pos++;
        }
      } else {
        return;
      }
    }
  }

  private boolean startsWith(String s, int end) {
    if (pos + s.length() > end) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      if (pdf[pos + i] != s.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  /** A referenced value, parsed from each of the object's definitions; null when it has none. */
  private Object resolve(Object value) {
    if (!(value instanceof Ref ref)) {
      return value;
    }
    List<Integer> definitions = definitions(ref.number());
    if (definitions.size() > 1) {
      throw new UnreadableDocumentException(UNREADABLE);
    }
    if (definitions.isEmpty()) {
      return null;
    }
    int start = definitions.getFirst();
    int end = (int) Math.min(pdf.length, (long) start + MAX_DICTIONARY_BYTES);
    pos = start;
    kept = 0;
    try {
      Object resolved = value(0, true, false, end);
      return resolved instanceof Ref ? null : resolved;
    } catch (Malformed e) {
      return null;
    }
  }

  // ---- measuring ----

  private void measure(int keyword, Map<String, Object> dictionary) {
    boolean objectStream = isName(dictionary.get("Type"), "ObjStm")
        || (dictionary.containsKey("N") && dictionary.containsKey("First"));
    if (isName(dictionary.get("Subtype"), "Image") && !objectStream) {
      return; // Text extraction never decodes an image; a CMap or font claiming to be one is measured after loading.
    }
    Object named = dictionary.get("Filter");
    if (named instanceof Ref) {
      named = resolve(named);
      if (named == null) {
        throw new UnreadableDocumentException(UNREADABLE); // PDFBox would find it, perhaps in an object stream.
      }
    }
    COSBase filters = filters(named);
    if (filters == null) {
      return;
    }
    List<Filter> chain;
    try {
      chain = PdfStreams.beforeImageCodec(filters);
    } catch (IOException e) {
      return; // A filter PDFBox doesn't know: it decodes nothing from this stream either.
    }
    if (chain.isEmpty()) {
      return;
    }
    Object parms = dictionary.containsKey("DecodeParms") ? dictionary.get("DecodeParms") : dictionary.get("DP");
    COSDictionary parameters = new COSDictionary();
    parameters.setItem(COSName.FILTER, filters);
    COSBase decodeParms = decodeParms(resolve(parms));
    if (decodeParms != null) {
      parameters.setItem(COSName.DECODE_PARMS, decodeParms);
    }
    long max = objectStream ? Math.min(MAX_OBJECT_STREAM_BYTES, limits.maxDecodedBytes()) : limits.maxDecodedBytes();
    int start = dataStart(keyword);
    int end = dataEnd(start, dictionary.get("Length"));
    PdfStreams.Counter counter = new PdfStreams.Counter(max) {
      @Override
      void charged(int bytes) {
        total += bytes;
        if (total > limits.maxTotalBytes()) {
          throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
        }
      }
    };
    PdfStreams.decode(new ByteArrayInputStream(pdf, start, end - start), chain, parameters, counter, max);
  }

  /** After the keyword, any spaces and one line break, as PDFBox reads it. */
  private int dataStart(int keyword) {
    int i = keyword + STREAM.length;
    while (i < pdf.length && pdf[i] == ' ') {
      i++;
    }
    if (i < pdf.length && pdf[i] == '\r') {
      i++;
      if (i < pdf.length && pdf[i] == '\n') {
        i++;
      }
    } else if (i < pdf.length && pdf[i] == '\n') {
      i++;
    }
    return i;
  }

  /** At a direct length that {@code endstream} follows, else the end of the file. */
  private int dataEnd(int start, Object length) {
    if (length instanceof Long direct && direct >= 0 && start + direct <= pdf.length) {
      int i = start + (int) (long) direct;
      while (i < pdf.length && isWhitespace(pdf[i])) {
        i++;
      }
      pos = i;
      if (startsWith("endstream", pdf.length) || startsWith("endobj", pdf.length)) {
        return start + (int) (long) direct;
      }
    }
    return pdf.length;
  }

  private static COSBase filters(Object value) {
    if (value instanceof Name name) {
      return cosName(name.value());
    }
    if (value instanceof List<?> list) {
      COSArray array = new COSArray();
      for (Object item : list) {
        if (item instanceof Name name) {
          array.add(cosName(name.value()));
        }
      }
      return array;
    }
    return null;
  }

  private static COSName cosName(String name) {
    COSName known = PdfStreams.TEXT_FILTERS.get(name);
    return known != null ? known : PdfStreams.IMAGE_FILTERS.contains(name) ? COSName.getPDFName(name) : COSName.getPDFName("Unknown");
  }

  private COSBase decodeParms(Object value) {
    if (value instanceof Map<?, ?> map) {
      COSDictionary dictionary = new COSDictionary();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (DECODE_PARAMETERS.contains((String) entry.getKey()) && entry.getValue() instanceof Long number) {
          dictionary.setItem(COSName.getPDFName((String) entry.getKey()), COSInteger.get(number));
        }
      }
      return dictionary;
    }
    if (value instanceof List<?> list) {
      COSArray array = new COSArray();
      for (Object item : list) {
        COSBase parms = decodeParms(item instanceof Ref ? null : item);
        array.add(parms == null ? COSNull.NULL : parms);
      }
      return array;
    }
    return null;
  }

  private static boolean isName(Object value, String name) {
    return value instanceof Name n && n.value().equals(name);
  }

  // ---- bytes ----

  private int indexOf(byte[] needle, int from) {
    outer:
    for (int i = indexOf(needle[0], from, pdf.length); i >= 0; i = indexOf(needle[0], i + 1, pdf.length)) {
      if (i + needle.length > pdf.length) {
        return -1;
      }
      for (int k = 1; k < needle.length; k++) {
        if (pdf[i + k] != needle[k]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private int indexOf(byte b, int from, int end) {
    for (int i = from; i < end; i++) {
      if (pdf[i] == b) {
        return i;
      }
    }
    return -1;
  }

  private static boolean isWhitespace(byte b) {
    return b == ' ' || b == '\n' || b == '\r' || b == '\t' || b == '\f' || b == 0;
  }

  private static boolean isDelimiter(byte b) {
    return b == '(' || b == ')' || b == '<' || b == '>' || b == '[' || b == ']' || b == '{' || b == '}' || b == '/' || b == '%';
  }

  private static int hex(byte b) {
    return Character.digit(b, 16);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.ISO_8859_1);
  }

  private record Name(String value) {}

  private record Ref(int number) {}

  /** The bytes from a header do not parse as an object. */
  private static final class Malformed extends RuntimeException {
    Malformed() {
      super(null, null, false, false);
    }
  }
}
