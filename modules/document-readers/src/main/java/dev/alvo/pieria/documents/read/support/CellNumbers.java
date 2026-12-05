package dev.alvo.pieria.documents.read.support;

import java.math.BigDecimal;
import java.math.MathContext;

/** Renders spreadsheet numbers the way Excel's General format does. */
public final class CellNumbers {

  private CellNumbers() {}

  /** The number in {@code text} in General format; the raw text when it is not a finite number. */
  public static String display(String text) {
    double value;
    try {
      value = Double.parseDouble(text.strip());
    } catch (NumberFormatException notANumber) {
      return text;
    }
    return Double.isNaN(value) || Double.isInfinite(value) ? text : general(value);
  }

  /** Like Excel's General format: 15 significant digits, plain notation in [1e-9, 1e15). */
  public static String general(double value) {
    if (value == 0) {
      return "0";
    }
    BigDecimal rounded = new BigDecimal(value).round(new MathContext(15)).stripTrailingZeros();
    double magnitude = Math.abs(value);
    if (magnitude >= 1e-9 && magnitude < 1e15) {
      return rounded.toPlainString();
    }
    String digits = rounded.unscaledValue().abs().toString();
    int exponent = digits.length() - rounded.scale() - 1;
    String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
    return (value < 0 ? "-" : "") + mantissa + "E" + (exponent < 0 ? "-" : "+") + Math.abs(exponent);
  }
}
