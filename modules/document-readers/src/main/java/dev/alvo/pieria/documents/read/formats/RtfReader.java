package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.SectionParts;
import dev.alvo.pieria.documents.read.support.SectionSplitter;
import dev.alvo.pieria.documents.read.support.TextDecoding;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rich Text Format, read by a small single-pass tokenizer: groups, control words and control symbols.
 * Body text becomes paragraphs; a paragraph with {@code \outlinelevelN} is a heading and starts a
 * section, otherwise the paragraphs are packed into {@code part N}. {@code \info} gives the title and the
 * revision (else creation) time, read as UTC because RTF carries no zone.
 *
 * <p>{@code \'hh} is always decoded as Windows-1252, whatever {@code \ansicpgN} says: the document
 * readers allow no other charsets, so a double-byte code page (Shift-JIS, GBK ...) yields Latin
 * look-alikes for its byte escapes; Unicode escapes, which is what such producers also write, is
 * exact. Hostile input is bounded: group nesting, numeric parameters (10 characters, sign included),
 * control-word length and {@code \binN} lengths are checked, and one pass over the bytes does all the work.
 */
public final class RtfReader implements DocumentReader {

  private static final int MAX_DEPTH = 1_000;
  private static final int MAX_WORD = 32;
  private static final int MAX_PARAM = 10;
  private static final int MAX_HEADING_LEVEL = 6;
  private static final Pattern MARKDOWN_HEADING = Pattern.compile("(?m)^(#{1,6}\\s)");

  // Destinations that hold no body text.
  private static final Set<String> SKIPPED =
      Set.of(
          "fonttbl", "colortbl", "stylesheet", "pict", "object", "header", "headerl", "headerr",
          "headerf", "footer", "footerl", "footerr", "footerf", "listtable", "listoverridetable",
          "filetbl", "revtbl", "rsidtbl", "generator", "themedata", "colorschememapping",
          "datastore", "latentstyles", "xmlnstbl", "fldinst", "private", "template", "shppict",
          "nonshppict", "blipuid", "objdata", "pnseclvl", "operator", "author", "company",
          "manager", "category", "keywords", "subject", "comment", "doccomm", "hlinkbase");

  private static final int BODY = 0;
  private static final int SKIP = 1;
  private static final int INFO = 2;
  private static final int TITLE = 3;
  private static final int REVISED = 4;
  private static final int CREATED = 5;

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "rtf",
          "Rich text document",
          List.of("rtf"),
          List.of("application/rtf", "text/rtf"),
          "application/rtf",
          false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return probe.startsWithAscii("{\\rtf");
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    Tokenizer t = new Tokenizer(input.bytes());
    t.run();
    return new ReadDocument(
        t.title(),
        t.date(),
        new CellBudget(input).parts(parts(t.paragraphs, input.limits().maxPartChars())));
  }

  private record Paragraph(int level, String text) {}

  private static List<ReadPart> parts(List<Paragraph> paragraphs, int maxPartChars) {
    boolean outlined = paragraphs.stream().anyMatch(p -> p.level() > 0);
    List<String> blocks = new ArrayList<>(paragraphs.size());
    for (Paragraph p : paragraphs) {
      if (!outlined) {
        blocks.add(p.text());
      } else if (p.level() > 0) {
        blocks.add("#".repeat(p.level()) + " " + p.text().replace('\n', ' '));
      } else {
        blocks.add(MARKDOWN_HEADING.matcher(p.text()).replaceAll("\\\\$1"));
      }
    }
    String all = String.join("\n\n", blocks);
    if (outlined) {
      return SectionParts.of(all, maxPartChars);
    }
    List<ReadPart> parts = new ArrayList<>();
    for (String piece : SectionSplitter.pack(all, maxPartChars)) {
      String body = piece.strip();
      if (!body.isEmpty()) {
        parts.add(new ReadPart(new LinkedHashMap<>(), "part " + (parts.size() + 1), body));
      }
    }
    return parts;
  }

  /** One pass over the bytes; the group stack is two int arrays, so nothing here can recurse. */
  private static final class Tokenizer {
    final byte[] in;
    int pos;
    int depth;
    final int[] stackUc = new int[MAX_DEPTH + 1];
    final int[] stackMode = new int[MAX_DEPTH + 1];
    int uc = 1;
    int mode = BODY;
    int pendingSkip;
    boolean groupStart;
    boolean done; // the root group has closed; anything after it is not part of the document
    int outline = -1;
    final StringBuilder para = new StringBuilder();
    final StringBuilder title = new StringBuilder();
    final long[] revised = new long[5];
    final long[] created = new long[5];
    final List<Paragraph> paragraphs = new ArrayList<>();

    Tokenizer(byte[] in) {
      this.in = in;
    }

    void run() {
      if (in.length < 5 || in[0] != '{' || in[1] != '\\' || in[2] != 'r' || in[3] != 't' || in[4] != 'f') {
        throw bad();
      }
      while (pos < in.length && !done) {
        int c = in[pos] & 0xFF;
        switch (c) {
          case '{' -> open();
          case '}' -> close();
          case '\\' -> control();
          case '\r', '\n' -> pos++;
          default -> {
            groupStart = false;
            pos++;
            if (c >= 0x20 && c != 0x7F) {
              literal(TextDecoding.windows1252Char(c));
            } else if (c == '\t') {
              literal(' ');
            }
          }
        }
      }
      if (!done) {
        throw bad();
      }
      endParagraph();
    }

    String title() {
      String t = title.toString().strip();
      return t.isEmpty() ? null : ReadPart.capName(t);
    }

    Instant date() {
      Instant at = instant(revised);
      return at != null ? at : instant(created);
    }

    private static Instant instant(long[] f) {
      if (f[0] < 1 || f[0] > 9999 || f[1] < 1 || f[2] < 1) {
        return null;
      }
      try {
        return LocalDateTime.of((int) f[0], (int) f[1], (int) f[2], (int) f[3], (int) f[4])
            .toInstant(ZoneOffset.UTC);
      } catch (DateTimeException invalid) {
        return null;
      }
    }

    private void open() {
      if (depth >= MAX_DEPTH) {
        throw bad();
      }
      stackUc[depth] = uc;
      stackMode[depth] = mode;
      depth++;
      pos++;
      pendingSkip = 0;
      groupStart = true;
    }

    private void close() {
      if (depth == 0) {
        throw bad();
      }
      depth--;
      uc = stackUc[depth];
      mode = stackMode[depth];
      pendingSkip = 0;
      groupStart = false;
      pos++;
      done = depth == 0;
    }

    private void control() {
      pos++; // the backslash
      if (pos >= in.length) {
        return;
      }
      int c = in[pos] & 0xFF;
      if (isLetter(c)) {
        word();
        return;
      }
      pos++;
      boolean start = groupStart;
      groupStart = false;
      if (c != '\'' && c != '\\' && c != '{' && c != '}') {
        pendingSkip = 0; // a control symbol ends the fallback; escaped characters are the fallback
      }
      switch (c) {
        case '*' -> {
          if (start) {
            mode = SKIP;
          }
        }
        case '\'' -> hex();
        case '\\', '{', '}' -> literal((char) c);
        case '~' -> literal(' ');
        case '_' -> literal('-');
        case '\r', '\n' -> {
          if (mode == BODY) {
            endParagraph();
          }
        }
        default -> {}
      }
    }

    private void hex() {
      int hi = pos < in.length ? Character.digit(in[pos] & 0xFF, 16) : -1;
      int lo = pos + 1 < in.length ? Character.digit(in[pos + 1] & 0xFF, 16) : -1;
      if (hi < 0 || lo < 0) {
        return; // a broken escape carries nothing
      }
      pos += 2;
      if (pendingSkip > 0) {
        pendingSkip--;
        return;
      }
      emit(TextDecoding.windows1252Char(hi * 16 + lo));
    }

    private void word() {
      int start = pos;
      while (pos < in.length && isLetter(in[pos] & 0xFF)) {
        pos++;
      }
      if (pos - start > MAX_WORD) {
        throw bad();
      }
      String name = new String(in, start, pos - start, StandardCharsets.ISO_8859_1);
      boolean hasParam = false;
      long param = 0;
      int numStart = pos;
      boolean negative = pos < in.length && in[pos] == '-';
      int digitsFrom = negative ? pos + 1 : pos;
      int end = digitsFrom;
      while (end < in.length && in[end] >= '0' && in[end] <= '9') {
        end++;
      }
      if (end > digitsFrom) {
        if (end - numStart > MAX_PARAM) {
          throw bad();
        }
        param = Long.parseLong(new String(in, digitsFrom, end - digitsFrom, StandardCharsets.ISO_8859_1));
        if (negative) {
          param = -param;
        }
        hasParam = true;
        pos = end;
      }
      if (pos < in.length && in[pos] == ' ') {
        pos++;
      }
      if (groupStart) {
        groupStart = false;
        destination(name);
      }
      if (!name.equals("u")) {
        pendingSkip = 0; // a control word ends the Unicode fallback
      }
      if (name.equals("bin")) {
        if (!hasParam || param < 0 || param > in.length - pos) {
          throw bad();
        }
        pos += (int) param;
        return;
      }
      if (mode == SKIP) {
        return;
      }
      if (mode == REVISED || mode == CREATED) {
        date(mode == REVISED ? revised : created, name, param);
        return;
      }
      textWord(name, hasParam, param);
    }

    private void destination(String name) {
      if (mode == BODY) {
        if (SKIPPED.contains(name)) {
          mode = SKIP;
        } else if (name.equals("info")) {
          mode = INFO;
        }
      } else if (mode == INFO) {
        mode =
            switch (name) {
              case "title" -> TITLE;
              case "revtim" -> REVISED;
              case "creatim" -> CREATED;
              default -> SKIP;
            };
      }
    }

    private static void date(long[] fields, String name, long value) {
      switch (name) {
        case "yr" -> fields[0] = value;
        case "mo" -> fields[1] = value;
        case "dy" -> fields[2] = value;
        case "hr" -> fields[3] = value;
        case "min" -> fields[4] = value;
        default -> {}
      }
    }

    private void textWord(String name, boolean hasParam, long param) {
      switch (name) {
        case "u" -> {
          if (hasParam) {
            long v = param < 0 ? param + 65_536 : param;
            emit((char) (v & 0xFFFF));
            pendingSkip = uc;
          }
        }
        case "uc" -> uc = (int) Math.max(0, Math.min(param, Integer.MAX_VALUE));
        case "par", "sect", "page" -> {
          if (mode == BODY) {
            endParagraph();
          }
        }
        case "row" -> {
          if (mode == BODY) {
            String cells = para.toString().stripTrailing();
            para.setLength(0);
            para.append(cells.endsWith("|") ? cells.substring(0, cells.length() - 1) : cells);
            endParagraph();
          }
        }
        case "line" -> emit('\n');
        case "tab", "emspace", "enspace", "qmspace" -> emit(' ');
        case "cell" -> {
          if (mode == BODY) {
            para.append(" | ");
          }
        }
        case "emdash" -> emit('—');
        case "endash" -> emit('–');
        case "bullet" -> emit('•');
        case "lquote" -> emit('‘');
        case "rquote" -> emit('’');
        case "ldblquote" -> emit('“');
        case "rdblquote" -> emit('”');
        case "pard" -> {
          if (mode == BODY) {
            outline = -1;
          }
        }
        case "outlinelevel" -> {
          if (mode == BODY) {
            outline = hasParam && param >= 0 && param <= 8 ? (int) param : -1;
          }
        }
        default -> {}
      }
    }

    /** A character that arrived as itself or as an escape; the skip-count fallback is dropped here. */
    private void literal(char ch) {
      if (pendingSkip > 0) {
        pendingSkip--;
        return;
      }
      emit(ch);
    }

    private void emit(char ch) {
      if (mode == BODY) {
        para.append(ch);
      } else if (mode == TITLE) {
        title.append(ch == '\n' ? ' ' : ch);
      }
    }

    private void endParagraph() {
      String text = para.toString().strip();
      para.setLength(0);
      if (!text.isEmpty()) {
        int level = outline >= 0 ? Math.min(MAX_HEADING_LEVEL, outline + 1) : 0;
        paragraphs.add(new Paragraph(level, text));
      }
    }

    private static boolean isLetter(int c) {
      return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static UnreadableDocumentException bad() {
      return new UnreadableDocumentException("the file could not be read");
    }
  }
}
