package dev.apksim.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The JSON of the browser's debugging protocol: objects as LinkedHashMap, arrays as ArrayList, numbers as Double. */
final class J {
  private final String s;
  private int i;

  private J(String s) {
    this.s = s;
  }

  static Object parse(String text) {
    J p = new J(text);
    Object v = p.value();
    p.ws();
    if (p.i != p.s.length()) throw new IllegalArgumentException("JSON: trailing text at " + p.i);
    return v;
  }

  /** {@code obj("a", 1, "b", "x")}: an object of the pairs. */
  static Map<String, Object> obj(Object... pairs) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int k = 0; k + 1 < pairs.length; k += 2) m.put((String) pairs[k], pairs[k + 1]);
    return m;
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> map(Object o) {
    return o instanceof Map ? (Map<String, Object>) o : Map.of();
  }

  @SuppressWarnings("unchecked")
  static List<Object> list(Object o) {
    return o instanceof List ? (List<Object>) o : List.of();
  }

  static String str(Object o) {
    return o instanceof String t ? t : o == null ? "" : String.valueOf(o);
  }

  static double num(Object o) {
    return o instanceof Number n ? n.doubleValue() : 0;
  }

  static int integer(Object o) {
    return o instanceof Number n ? n.intValue() : o instanceof String t && !t.isEmpty() ? (int) Long.parseLong(t) : 0;
  }

  /** {@code at(m, "a", "b")}: m.a.b, or null where a step is missing. */
  static Object at(Object o, String... path) {
    for (String k : path) o = o instanceof Map<?, ?> m ? m.get(k) : null;
    return o;
  }

  private void ws() {
    while (i < s.length() && s.charAt(i) <= ' ') i++;
  }

  private Object value() {
    ws();
    if (i >= s.length()) throw new IllegalArgumentException("JSON: ends early");
    char c = s.charAt(i);
    switch (c) {
      case '{' -> {
        i++;
        Map<String, Object> m = new LinkedHashMap<>();
        ws();
        if (s.charAt(i) == '}') {
          i++;
          return m;
        }
        while (true) {
          ws();
          String k = string();
          ws();
          i++;  // ':'
          m.put(k, value());
          ws();
          if (s.charAt(i++) == '}') return m;
        }
      }
      case '[' -> {
        i++;
        List<Object> l = new ArrayList<>();
        ws();
        if (s.charAt(i) == ']') {
          i++;
          return l;
        }
        while (true) {
          l.add(value());
          ws();
          if (s.charAt(i++) == ']') return l;
        }
      }
      case '"' -> {
        return string();
      }
      case 't' -> {
        i += 4;
        return Boolean.TRUE;
      }
      case 'f' -> {
        i += 5;
        return Boolean.FALSE;
      }
      case 'n' -> {
        i += 4;
        return null;
      }
      default -> {
        int start = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
        if (start == i) throw new IllegalArgumentException("JSON: unexpected '" + c + "' at " + i);
        return Double.parseDouble(s.substring(start, i));
      }
    }
  }

  private String string() {
    i++;  // the opening quote
    StringBuilder b = null;
    int start = i;
    while (true) {
      char c = s.charAt(i);
      if (c == '"') {
        String r = b == null ? s.substring(start, i) : b.append(s, start, i).toString();
        i++;
        return r;
      }
      if (c == '\\') {
        if (b == null) b = new StringBuilder();
        b.append(s, start, i);
        char e = s.charAt(i + 1);
        i += 2;
        switch (e) {
          case 'n' -> b.append('\n');
          case 't' -> b.append('\t');
          case 'r' -> b.append('\r');
          case 'b' -> b.append('\b');
          case 'f' -> b.append('\f');
          case 'u' -> {
            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
            i += 4;
          }
          default -> b.append(e);
        }
        start = i;
      } else {
        i++;
      }
    }
  }

  static String write(Object v) {
    StringBuilder b = new StringBuilder();
    write(b, v);
    return b.toString();
  }

  private static void write(StringBuilder b, Object v) {
    if (v == null) {
      b.append("null");
    } else if (v instanceof String t) {
      quote(b, t);
    } else if (v instanceof Number n) {
      double d = n.doubleValue();
      if (d == Math.rint(d) && Math.abs(d) < 1e15) b.append((long) d);
      else b.append(d);
    } else if (v instanceof Boolean) {
      b.append(v);
    } else if (v instanceof Map<?, ?> m) {
      b.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> e : m.entrySet()) {
        if (!first) b.append(',');
        first = false;
        quote(b, String.valueOf(e.getKey()));
        b.append(':');
        write(b, e.getValue());
      }
      b.append('}');
    } else if (v instanceof Iterable<?> l) {
      b.append('[');
      boolean first = true;
      for (Object o : l) {
        if (!first) b.append(',');
        first = false;
        write(b, o);
      }
      b.append(']');
    } else {
      quote(b, String.valueOf(v));
    }
  }

  static String quote(String t) {
    StringBuilder b = new StringBuilder();
    quote(b, t);
    return b.toString();
  }

  private static void quote(StringBuilder b, String t) {
    b.append('"');
    for (int k = 0; k < t.length(); k++) {
      char c = t.charAt(k);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
          else b.append(c);
        }
      }
    }
    b.append('"');
  }
}
