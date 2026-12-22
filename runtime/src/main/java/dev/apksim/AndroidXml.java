package dev.apksim;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import javax.xml.transform.Result;
import javax.xml.transform.Source;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.dom.DOMResult;
import javax.xml.transform.sax.SAXResult;
import javax.xml.transform.sax.TransformerHandler;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathExpression;
import javax.xml.xpath.XPathExpressionException;
import org.apache.harmony.xml.dom.DOMImplementationImpl;
import org.apache.harmony.xml.parsers.DocumentBuilderFactoryImpl;
import org.apache.harmony.xml.parsers.SAXParserFactoryImpl;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.ext.DefaultHandler2;

/**
 * Android's SAX and DOM parsers for app code that asks javax.xml.parsers (the translator, {@code
 * MethodTranslator.XML_HOOKS}) and for the framework's ({@link FrameworkFlattener}). libcore's factories make these
 * classes whatever the system properties and META-INF/services say; the JDK's make its Xerces, which opened a document's
 * external DTD and entities, as Android's never do (issue 1169). apksim's own parsing stays with the JDK's: it calls the
 * factories itself.
 *
 * <p>Android's DOM takes nodes of its own classes only (importNode casts), and javax.xml's transformers and XPath are
 * still the JDK's, which make Xerces documents. So where they would make one for the app, it is Android's here, and
 * this class fills it ({@link DomFiller}).
 */
public final class AndroidXml {
  private AndroidXml() {}

  public static SAXParserFactory saxFactory() {
    return new SAXParserFactoryImpl();
  }

  public static DocumentBuilderFactory domFactory() {
    return new DocumentBuilderFactoryImpl();
  }

  public static DocumentBuilderFactory domNsFactory() {
    DocumentBuilderFactory f = domFactory();
    f.setNamespaceAware(true);
    return f;
  }

  /**
   * The method app code's {@code m.invoke(null)} runs: the one here for a parser factory's {@code newInstance()} and
   * DocumentBuilderFactory's other three (SAXParserFactory has none of those on Android, through API 37).
   */
  static Method reflected(Method m) {
    if (m.getParameterCount() != 0) return m;
    Class<?> c = m.getDeclaringClass();
    boolean sax = c == SAXParserFactory.class;
    if (!sax && c != DocumentBuilderFactory.class) return m;
    String hook = switch (m.getName()) {
      case "newInstance" -> sax ? "saxFactory" : "domFactory";
      case "newDefaultInstance" -> sax ? null : "domFactory";
      case "newNSInstance", "newDefaultNSInstance" -> sax ? null : "domNsFactory";
      default -> null;
    };
    if (hook == null) return m;
    try {
      return AndroidXml.class.getMethod(hook);
    } catch (NoSuchMethodException e) {
      throw new AssertionError(e);
    }
  }

  public static void transform(Transformer t, Source source, Result result) throws TransformerException {
    t.transform(source, filled(t, result));
  }

  public static void setResult(TransformerHandler h, Result result) {
    h.setResult(filled(h, result));
  }

  /**
   * What the JDK's transformer writes to for the app's DOMResult: a {@link DomFiller}, over an empty document of
   * Android's if it has no node, as Android's own transformer begins (TransformerIdentityImpl). Any other result is
   * itself.
   */
  private static Result filled(Object transformer, Result result) {
    if (!isJdks(transformer) || !(result instanceof DOMResult d)) return result;
    if (d.getNode() == null) d.setNode(DOMImplementationImpl.getInstance().createDocument(null, null, null));
    DomFiller filler = new DomFiller(d);
    SAXResult events = new SAXResult(filler);
    events.setLexicalHandler(filler);
    return events;
  }

  /**
   * Adds the nodes a transformer reports to a DOMResult's, as Android's org.apache.xml.utils.DOMBuilder does: the
   * JDK's SAX2DOM passes "" for no namespace, which Android's DOM keeps (Xerces made it null). As SAX2DOM, it makes a
   * CDATA section text, since the JDK's serializer reports its end late, and drops text outside the document element.
   */
  private static final class DomFiller extends DefaultHandler2 {
    private final Document document;
    private final Node root;
    private final Node before;
    private final List<String> declared = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private Node current;

    DomFiller(DOMResult result) {
      root = current = result.getNode();
      before = result.getNextSibling();
      document = root instanceof Document d ? d : root.getOwnerDocument();
    }

    private void add(Node node) {
      current.insertBefore(node, current == root ? before : null);
    }

    private void addText() {
      if (text.isEmpty()) return;
      add(document.createTextNode(text.toString()));
      text.setLength(0);
    }

    @Override public void startPrefixMapping(String prefix, String uri) {
      declared.add(prefix == null || prefix.isEmpty() ? "xmlns" : "xmlns:" + prefix);
      declared.add(uri);
    }

    @Override public void startElement(String uri, String localName, String name, Attributes attributes) {
      addText();
      Element e = document.createElementNS(orNull(uri), name);
      for (int i = 0; i < declared.size(); i += 2) {
        e.setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, declared.get(i), declared.get(i + 1));
      }
      declared.clear();
      for (int i = 0; i < attributes.getLength(); i++) {
        String a = attributes.getQName(i);
        boolean declares = a.equals("xmlns") || a.startsWith("xmlns:");
        e.setAttributeNS(declares ? XMLConstants.XMLNS_ATTRIBUTE_NS_URI : orNull(attributes.getURI(i)), a, attributes.getValue(i));
      }
      add(e);
      current = e;
    }

    @Override public void endElement(String uri, String localName, String name) {
      addText();
      current = current.getParentNode();
    }

    @Override public void endDocument() {
      addText();
    }

    @Override public void characters(char[] chars, int start, int length) {
      if (current != document) text.append(chars, start, length);
    }

    @Override public void ignorableWhitespace(char[] chars, int start, int length) {
      characters(chars, start, length);
    }

    @Override public void processingInstruction(String target, String data) {
      addText();
      add(document.createProcessingInstruction(target, data));
    }

    @Override public void comment(char[] chars, int start, int length) {
      addText();
      add(document.createComment(new String(chars, start, length)));
    }

    private static String orNull(String uri) {
      return uri == null || uri.isEmpty() ? null : uri;
    }
  }

  public static String evaluate(XPath x, String expression, InputSource source) throws XPathExpressionException {
    return isJdks(x) ? (String) x.evaluate(expression, parse(source), XPathConstants.STRING) : x.evaluate(expression, source);
  }

  public static Object evaluate(XPath x, String expression, InputSource source, QName type) throws XPathExpressionException {
    return isJdks(x) ? x.evaluate(expression, parse(source), type) : x.evaluate(expression, source, type);
  }

  public static String evaluate(XPathExpression x, InputSource source) throws XPathExpressionException {
    return isJdks(x) ? (String) x.evaluate(parse(source), XPathConstants.STRING) : x.evaluate(source);
  }

  public static Object evaluate(XPathExpression x, InputSource source, QName type) throws XPathExpressionException {
    return isJdks(x) ? x.evaluate(parse(source), type) : x.evaluate(source, type);
  }

  private static Document parse(InputSource source) throws XPathExpressionException {
    if (source == null) throw new NullPointerException("source == null");
    try {
      return domNsFactory().newDocumentBuilder().parse(source);
    } catch (ParserConfigurationException | SAXException | IOException e) {
      throw new XPathExpressionException(e);
    }
  }

  /** Not one the app brought (Saxon, Xalan), which makes documents its own way, on a device too. */
  private static boolean isJdks(Object o) {
    return o != null && o.getClass().getClassLoader() == null;
  }
}
