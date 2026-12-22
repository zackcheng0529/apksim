package dev.apksim.composeapp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.XMLConstants
import javax.xml.namespace.NamespaceContext
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.Source
import javax.xml.transform.TransformerException
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMResult
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.sax.SAXSource
import javax.xml.transform.sax.SAXTransformerFactory
import javax.xml.transform.stream.StreamResult
import javax.xml.transform.stream.StreamSource
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathExpressionException
import javax.xml.xpath.XPathFactory
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.w3c.dom.DOMException
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import org.xml.sax.Attributes
import org.xml.sax.HandlerBase
import org.xml.sax.InputSource
import org.xml.sax.SAXNotRecognizedException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

/**
 * javax.xml's SAX and DOM parsers are Android's (issue 1169: the JDK's Xerces was handed out, which opened a document's
 * external DTD and put an external entity's file into it), and what else in javax.xml reads or makes documents works
 * with Android's. What is expected is read in AOSP's source (SAXParserFactoryImpl, DocumentBuilderFactoryImpl,
 * DocumentBuilderImpl, KXmlParser, ExpatParser and org.apache.harmony.xml.dom), not measured on a device.
 */
@RunWith(AndroidJUnit4::class)
class JavaxXmlTest {
  private val android = "org.apache.harmony.xml."

  private fun parse(xml: String, namespaces: Boolean = true): Document =
    DocumentBuilderFactory.newInstance().apply { isNamespaceAware = namespaces }.newDocumentBuilder()
      .parse(InputSource(StringReader(xml)))

  /** The elements, attributes and joined text a SAX parser reports. */
  private class Events : DefaultHandler() {
    val out = StringBuilder()
    override fun startElement(uri: String, localName: String, qName: String, a: Attributes) {
      out.append("<$uri|$localName|$qName")
      for (i in 0 until a.length) out.append(" ${a.getURI(i)}|${a.getLocalName(i)}|${a.getQName(i)}=${a.getValue(i)}")
      out.append('>')
    }
    override fun endElement(uri: String, localName: String, qName: String) { out.append("</$qName>") }
    override fun characters(c: CharArray, start: Int, length: Int) { out.append(c, start, length) }
  }

  private fun sax(xml: String, namespaces: Boolean = false) = Events().also {
    SAXParserFactory.newInstance().apply { isNamespaceAware = namespaces }.newSAXParser().parse(InputSource(StringReader(xml)), it)
  }.out.toString()

  private fun write(source: Source): String {
    val out = StringWriter()
    TransformerFactory.newInstance().newTransformer().apply { setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes") }
      .transform(source, StreamResult(out))
    return out.toString()
  }

  private fun write(node: Node) = write(DOMSource(node))

  /** Runs [body] with the URL of a server that answers 404 to everything, and returns how many asked. */
  private fun requests(body: (String) -> Unit): Int {
    val asked = AtomicInteger()
    ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
      thread(isDaemon = true) {
        while (true) {
          val s = runCatching { server.accept() }.getOrNull() ?: break
          asked.incrementAndGet()
          s.use {
            it.getInputStream().read()
            it.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
          }
        }
      }
      body("http://127.0.0.1:${server.localPort}/x.dtd")
    }
    return asked.get()
  }

  @Test
  fun theFactoriesAreAndroids() {
    assertEquals(android + "parsers.SAXParserFactoryImpl", SAXParserFactory.newInstance().javaClass.name)
    val byReference: () -> SAXParserFactory = SAXParserFactory::newInstance
    assertEquals(android + "parsers.SAXParserFactoryImpl", byReference().javaClass.name)
    assertEquals(android + "ExpatReader", SAXParserFactory.newInstance().newSAXParser().xmlReader.javaClass.name)
    val dom = android + "parsers.DocumentBuilderFactoryImpl"
    assertEquals(dom, DocumentBuilderFactory.newInstance().javaClass.name)
    assertFalse(DocumentBuilderFactory.newInstance().isNamespaceAware)
    assertEquals(dom, DocumentBuilderFactory.newDefaultInstance().javaClass.name)
    assertFalse(DocumentBuilderFactory.newDefaultInstance().isNamespaceAware)
    for (f in listOf(DocumentBuilderFactory.newNSInstance(), DocumentBuilderFactory.newDefaultNSInstance())) {
      assertEquals(dom, f.javaClass.name)
      assertTrue(f.isNamespaceAware)
    }
    assertEquals(android + "dom.DocumentImpl", DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument().javaClass.name)
    // By name, as on a device: the class is on the platform's class path.
    assertEquals(dom, DocumentBuilderFactory.newInstance(dom, javaClass.classLoader).javaClass.name)
  }

  @Test
  fun theFactoriesAreAndroidsByReflectionToo() {
    for ((name, impl) in listOf("SAXParserFactory" to "SAXParserFactoryImpl", "DocumentBuilderFactory" to "DocumentBuilderFactoryImpl")) {
      val factory = Class.forName("javax.xml.parsers.$name").getMethod("newInstance").invoke(null)!!
      assertEquals(android + "parsers." + impl, factory.javaClass.name)
    }
    for ((method, namespaces) in listOf("newDefaultInstance" to false, "newNSInstance" to true, "newDefaultNSInstance" to true)) {
      val factory = DocumentBuilderFactory::class.java.getMethod(method).invoke(null) as DocumentBuilderFactory
      assertEquals(method, android + "parsers.DocumentBuilderFactoryImpl", factory.javaClass.name)
      assertEquals(method, namespaces, factory.isNamespaceAware)
    }
  }

  /** The JDK's factories read these; Android's do not, whoever set them. */
  @Test
  fun systemPropertiesDoNotChooseTheFactory() {
    val names = listOf("javax.xml.parsers.SAXParserFactory", "javax.xml.parsers.DocumentBuilderFactory")
    val before = names.map { System.getProperty(it) }
    try {
      for (n in names) System.setProperty(n, "no.such.Factory")
      assertEquals(android + "parsers.SAXParserFactoryImpl", SAXParserFactory.newInstance().javaClass.name)
      assertEquals(android + "parsers.DocumentBuilderFactoryImpl", DocumentBuilderFactory.newInstance().javaClass.name)
    } finally {
      names.zip(before).forEach { (n, v) -> if (v == null) System.clearProperty(n) else System.setProperty(n, v) }
    }
  }

  @Test
  fun anExternalDtdIsNotFetched() {
    var asked = requests { url -> assertEquals("<||a>t</a>", sax("<!DOCTYPE a SYSTEM \"$url\"><a>t</a>")) }
    assertEquals("SAX", 0, asked)
    asked = requests { url ->
      val document = parse("<!DOCTYPE a PUBLIC \"p\" \"$url\"><a>t&other;</a>")
      assertEquals("t", document.documentElement.textContent)
      assertEquals(url, document.doctype.systemId)
      assertEquals("p", document.doctype.publicId)
    }
    assertEquals("DOM", 0, asked)
    asked = requests { url ->
      val source = InputSource(StringReader("<!DOCTYPE a SYSTEM \"$url\"><a>t</a>"))
      assertEquals("t", XPathFactory.newInstance().newXPath().evaluate("/a", source))
    }
    assertEquals("XPath", 0, asked)
    asked = requests { url ->
      val parser = Class.forName("android.net.wifi.hotspot2.omadm.XMLParser")
      val root = parser.getMethod("parse", String::class.java)
        .invoke(parser.getConstructor().newInstance(), "<!DOCTYPE a SYSTEM \"$url\"><a>t</a>")!!
      assertEquals("t", root.javaClass.getMethod("getText").invoke(root))
    }
    assertEquals("the framework's own", 0, asked)
  }

  @Test
  fun anExternalEntityIsNotRead() {
    val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "xxe.txt")
    file.writeText("FILE-CONTENT")
    try {
      val xml = "<!DOCTYPE a [<!ENTITY e SYSTEM \"${file.toURI()}\">]><a>[&e;]</a>"
      assertEquals("<||a>[]</a>", sax(xml))
      assertEquals("[]", parse(xml).documentElement.textContent)
      val xpath = XPathFactory.newInstance().newXPath()
      assertEquals("[]", xpath.evaluate("/a", InputSource(StringReader(xml))))
      assertEquals("[]", xpath.compile("/a").evaluate(InputSource(StringReader(xml))))
    } finally {
      file.delete()
    }
  }

  /** Expat puts an internal entity's text in; Android's DOM keeps the reference, with nothing below it. */
  @Test
  fun anInternalEntity() {
    val xml = "<!DOCTYPE a [<!ENTITY e \"v\">]><a>[&e;&#65;&lt;]</a>"
    assertEquals("<||a>[vA<]</a>", sax(xml))
    val a = parse(xml).documentElement
    assertEquals("[A<]", a.textContent)
    assertEquals(Node.ENTITY_REFERENCE_NODE, a.childNodes.item(1).nodeType)
    assertEquals("e", a.childNodes.item(1).nodeName)
  }

  @Test
  fun aHandlerMaySupplyAnEntity() {
    val handler = object : DefaultHandler() {
      val text = StringBuilder()
      override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader("from $systemId"))
      override fun characters(c: CharArray, start: Int, length: Int) { text.append(c, start, length) }
    }
    SAXParserFactory.newInstance().newSAXParser()
      .parse(InputSource(StringReader("<!DOCTYPE a [<!ENTITY e SYSTEM \"urn:e\">]><a>[&e;]</a>")), handler)
    assertEquals("[from urn:e]", handler.text.toString())
  }

  @Test
  fun whatAndroidRefusesIsRefused() {
    val doctype = "http://apache.org/xml/features/disallow-doctype-decl"
    val sax = SAXParserFactory.newInstance()
    assertThrows(SAXNotRecognizedException::class.java) { sax.setFeature(doctype, true) }
    assertThrows(SAXNotRecognizedException::class.java) { sax.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
    assertThrows(SAXNotRecognizedException::class.java) { sax.getFeature(doctype) }
    assertThrows(UnsupportedOperationException::class.java) { sax.isXIncludeAware = true }
    assertThrows(UnsupportedOperationException::class.java) { sax.isXIncludeAware = false }
    assertThrows(UnsupportedOperationException::class.java) { sax.schema }
    // A name it knows the start of is refused by the parser, not by the factory.
    sax.setFeature("http://xml.org/sax/features/external-general-entities", false)
    assertNotNull(sax.newSAXParser())
    sax.setFeature("http://xml.org/sax/features/external-general-entities", true)
    assertThrows(ParserConfigurationException::class.java) { sax.newSAXParser() }
    assertThrows(ParserConfigurationException::class.java) {
      SAXParserFactory.newInstance().apply { isValidating = true }.newSAXParser()
    }
    val dom = DocumentBuilderFactory.newInstance()
    assertThrows(ParserConfigurationException::class.java) { dom.setFeature(doctype, true) }
    assertThrows(ParserConfigurationException::class.java) { dom.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
    assertThrows(ParserConfigurationException::class.java) {
      dom.setFeature("http://xml.org/sax/features/external-general-entities", false)
    }
    assertThrows(IllegalArgumentException::class.java) { dom.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
    assertThrows(UnsupportedOperationException::class.java) { dom.isXIncludeAware = true }
    assertThrows(UnsupportedOperationException::class.java) { dom.isXIncludeAware = false }
    dom.isValidating = true
    assertThrows(ParserConfigurationException::class.java) { dom.newDocumentBuilder() }
    dom.isValidating = false
    // A library that hardens a factory where it can goes on with it.
    for (f in listOf(doctype, XMLConstants.FEATURE_SECURE_PROCESSING)) runCatching { dom.setFeature(f, true) }
    dom.isExpandEntityReferences = false
    assertEquals("t", dom.newDocumentBuilder().parse(InputSource(StringReader("<a>t</a>"))).documentElement.textContent)
  }

  @Test
  fun saxReadsADocument() {
    val xml = "<?xml version='1.0'?><!--c--><p:a xmlns:p='urn:p' p:x='1' y='&lt;2'>h\u00e9 &amp; \ud83d\ude00<b/><![CDATA[<c>]]></p:a>"
    val aware = "<urn:p|a|p:a urn:p|x|p:x=1 |y|y=<2>h\u00e9 & \ud83d\ude00<|b|b></b><c></p:a>"
    assertEquals(aware, sax(xml, namespaces = true))
    assertEquals("<||p:a |xmlns:p|xmlns:p=urn:p |p:x|p:x=1 |y|y=<2>h\u00e9 & \ud83d\ude00<||b></b><c></p:a>", sax(xml))
    // A factory that was told nothing says it is not aware of namespaces, and ExpatReader starts out aware of them.
    val factory = SAXParserFactory.newInstance()
    assertFalse(factory.isNamespaceAware)
    val parser = factory.newSAXParser()
    assertTrue(parser.isNamespaceAware)
    val bytes = Events().also { parser.parse(ByteArrayInputStream(xml.toByteArray()), it) }
    assertEquals(aware, bytes.out.toString())
    val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "a document \u00e9.xml").apply { writeText(xml) }
    try {
      assertEquals(aware, Events().also { parser.parse(file, it) }.out.toString())
      assertEquals("urn:p", DocumentBuilderFactory.newNSInstance().newDocumentBuilder().parse(file).documentElement.namespaceURI)
    } finally {
      file.delete()
    }
    val e = assertThrows(SAXParseException::class.java) { sax("<a>\n  <b></a>") }
    assertEquals(2, e.lineNumber)
    parser.reset()
    assertEquals(aware, Events().also { parser.parse(InputSource(StringReader(xml)), it) }.out.toString())
  }

  @Test
  @Suppress("DEPRECATION")
  fun sax1Parses() {
    val names = mutableListOf<String>()
    SAXParserFactory.newInstance().apply { isNamespaceAware = false }.newSAXParser()
      .parse(ByteArrayInputStream("<a><b x='1'/></a>".toByteArray()), object : HandlerBase() {
        override fun startElement(name: String, a: org.xml.sax.AttributeList) { names += name + a.length }
      })
    assertEquals(listOf("a0", "b1"), names)
  }

  @Test
  fun domReadsADocument() {
    val document = parse(
      "<?xml version='1.0'?><?t d e?><!--c--><p:a xmlns:p='urn:p' xmlns='urn:d' p:x='1' y='&lt;2'>\n" +
        " <b xml:lang='en'>h\u00e9 &amp; \ud83d\ude00</b><![CDATA[<c>]]></p:a>",
    )
    val a = document.documentElement
    assertEquals("urn:p a p p:a", "${a.namespaceURI} ${a.localName} ${a.prefix} ${a.tagName}")
    assertEquals("1", a.getAttributeNS("urn:p", "x"))
    assertEquals("<2", a.getAttribute("y"))
    val b = document.getElementsByTagNameNS("urn:d", "b").item(0) as Element
    assertEquals("h\u00e9 & \ud83d\ude00", b.textContent)
    assertEquals("en", b.getAttributeNS(XMLConstants.XML_NS_URI, "lang"))
    assertEquals(Node.CDATA_SECTION_NODE, a.lastChild.nodeType)
    assertEquals("\n h\u00e9 & \ud83d\ude00<c>", a.textContent)
    assertEquals(3, document.childNodes.length)
    assertNull(document.doctype)
    val plain = parse("<p:a xmlns:p='urn:p'/>", namespaces = false).documentElement
    assertEquals("p:a", plain.tagName)
    assertNull(plain.localName)
    val e = assertThrows(SAXParseException::class.java) { parse("<a>\n  <b></a>") }
    assertEquals(2, e.lineNumber)
    assertThrows(SAXParseException::class.java) { parse("") }
  }

  @Test
  fun aDocumentIsWritten() {
    val xml = "<p:a xmlns:p=\"urn:p\" p:x=\"1\"><!--c--><?t d?><b xmlns=\"urn:d\" y=\"&lt;\">h\u00e9 &amp; <c/></b></p:a>"
    assertEquals(xml, write(parse(xml)))
    assertEquals(xml, write(parse(xml, namespaces = false)))
    assertEquals(xml, write(parse(xml).documentElement.cloneNode(true)))
    assertThrows(DOMException::class.java) { parse(xml).cloneNode(true) }
    assertEquals("<b xmlns=\"urn:d\" y=\"&lt;\">h\u00e9 &amp; <c/></b>", write(parse(xml).documentElement.lastChild))
    assertEquals("<a>x<![CDATA[<y>]]></a>", write(parse("<a>x<![CDATA[<y>]]></a>")))
    val out = ByteArrayOutputStream()
    TransformerFactory.newInstance().newTransformer().apply {
      setOutputProperty(OutputKeys.INDENT, "yes")
      setOutputProperty(OutputKeys.ENCODING, "UTF-8")
      setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
      setOutputProperty(OutputKeys.DOCTYPE_SYSTEM, "urn:a")
    }.transform(DOMSource(parse("<a><b>1</b><b>2</b></a>")), StreamResult(out))
    val text = out.toString("UTF-8")
    assertTrue(text, text.contains("<!DOCTYPE a SYSTEM \"urn:a\">") && text.contains("\n  <b>1</b>"))
  }

  @Test
  fun aDocumentIsMade() {
    val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
    val root = document.createElement("root")
    document.appendChild(root)
    root.setAttribute("k", "v\"<")
    root.appendChild(document.createElement("child")).appendChild(document.createTextNode("one"))
    root.appendChild(document.createComment("two"))
    root.appendChild(document.createCDATASection("<three>"))
    val spaced = document.createElementNS("urn:n", "n:four")
    spaced.setAttributeNS("urn:n", "n:k", "5")
    root.appendChild(spaced)
    val expected = "<root k=\"v&quot;&lt;\"><child>one</child><!--two--><![CDATA[<three>]]><n:four xmlns:n=\"urn:n\" n:k=\"5\"/></root>"
    assertEquals(expected, write(document))
    assertEquals(expected, write(parse(write(document))))
    val made = document.implementation.createDocument("urn:m", "m:doc", document.implementation.createDocumentType("m:doc", "p", "s"))
    made.documentElement.appendChild(made.importNode(root, true))
    assertEquals("<m:doc xmlns:m=\"urn:m\">$expected</m:doc>", write(made.documentElement))
    assertEquals("s", made.doctype.systemId)
  }

  /** What else makes a Document for the app makes Android's: only those go into one another. */
  @Test
  fun everyDocumentIsOfOneKind() {
    val target = parse("<all/>")
    fun take(kind: String, node: Node?) {
      assertEquals(kind, android + "dom.DocumentImpl", (node!!.ownerDocument ?: node).javaClass.name)
      val element = if (node is Document) node.documentElement else node
      target.documentElement.appendChild(target.importNode(element, true))
      target.documentElement.appendChild(target.adoptNode(element))
    }
    val transformers = TransformerFactory.newInstance()
    val stream = DOMResult()
    transformers.newTransformer().transform(StreamSource(StringReader("<p:a xmlns:p='urn:p' p:x='1'>t<!--c--></p:a>")), stream)
    take("a stream's", stream.node)
    val copy = DOMResult()
    transformers.newTransformer().transform(DOMSource(parse("<b y='2'><c/></b>")), copy)
    take("a document's", copy.node)
    val sheet = DOMResult()
    transformers.newTemplates(DOMSource(parse(stylesheet))).newTransformer().transform(DOMSource(parse("<l><i>1</i><i>2</i></l>")), sheet)
    take("a stylesheet's", sheet.node)
    val handled = DOMResult()
    val handler = (transformers as SAXTransformerFactory).newTransformerHandler().apply { setResult(handled) }
    SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader.apply { contentHandler = handler }
      .parse(InputSource(StringReader("<d>s</d>")))
    take("a handler's", handled.node)
    fun source() = InputSource(StringReader("<e><f z='3'/></e>"))
    val xpath = XPathFactory.newInstance().newXPath()
    take("XPath's", xpath.evaluate("/e/f", source(), XPathConstants.NODE) as Node?)
    take("a compiled XPath's", (xpath.compile("//f").evaluate(source(), XPathConstants.NODESET) as NodeList).item(0))
    val twice = { s: String -> s + s }
    assertEquals(
      "<all>" + twice("<p:a xmlns:p=\"urn:p\" p:x=\"1\">t<!--c--></p:a>") + twice("<b y=\"2\"><c/></b>") +
        twice("<out n=\"2\"><v>1</v><v>2</v></out>") + twice("<d>s</d>") + twice("<f z=\"3\"/>") + twice("<f z=\"3\"/>") + "</all>",
      write(target),
    )
    // One the app passes is filled, and an element of one is added to.
    val own = parse("<own/>")
    val into = DOMResult(own.documentElement)
    transformers.newTransformer().transform(StreamSource(StringReader("<x/>")), into)
    assertSame(own.documentElement, into.node)
    assertEquals("<own><x/></own>", write(own))
  }

  /**
   * Transformers report no namespace as "", which Android's DOM keeps where Xerces made it null. Android's own
   * transformer fills a document through org.apache.xml.utils.DOMBuilder, which makes it null.
   */
  @Test
  fun aTransformersDocumentHasNoEmptyNamespace() {
    fun check(kind: String, document: Document, element: String, attribute: String) {
      val e = document.getElementsByTagNameNS(null, element).item(0) as Element?
      assertNotNull("$kind: no $element without a namespace", e)
      assertNull(kind, e!!.namespaceURI)
      assertEquals(kind, element, e.localName)
      assertEquals(kind, "2", e.getAttributeNS(null, attribute))
      assertNull(kind, e.getAttributeNode(attribute).namespaceURI)
    }
    val transformers = TransformerFactory.newInstance() as SAXTransformerFactory
    val xml = "<p:a xmlns:p='urn:p' xmlns='urn:d' p:x='1'><b xmlns='' y='2'>t<!--c--><?t d?><i/>u<![CDATA[<v>]]></b><c/></p:a>"
    fun checkAll(kind: String, document: Document) {
      check(kind, document, "b", "y")
      val a = document.documentElement
      assertEquals(kind, "urn:p a p 1", "${a.namespaceURI} ${a.localName} ${a.prefix} ${a.getAttributeNS("urn:p", "x")}")
      assertEquals(kind, "urn:d", a.getAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns"))
      assertEquals(kind, "urn:d", a.lastChild.namespaceURI)
      assertEquals(kind, listOf("#text", "#comment", "t", "i", "#text"), (0 until 5).map { a.firstChild.childNodes.item(it).nodeName })
      assertEquals(kind, "tu<v>", a.textContent)
      assertEquals(kind, xml.replace("<![CDATA[<v>]]>", "&lt;v>").replace('\'', '"'), write(document).replace("&gt;", ">"))
    }
    for ((kind, source) in listOf("a stream" to StreamSource(StringReader(xml)), "a document" to DOMSource(parse(xml)))) {
      val result = DOMResult()
      transformers.newTransformer().transform(source, result)
      checkAll(kind, result.node as Document)
    }
    val identity = DOMResult()
    val handler = transformers.newTransformerHandler().apply { setResult(identity) }
    SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader.apply {
      contentHandler = handler
      setProperty("http://xml.org/sax/properties/lexical-handler", handler)
    }.parse(InputSource(StringReader(xml)))
    checkAll("a handler", identity.node as Document)

    val list = "<l><i>1</i><i>2</i></l>"
    val sheet = DOMResult()
    transformers.newTransformer(DOMSource(parse(stylesheet))).transform(DOMSource(parse(list)), sheet)
    check("a stylesheet", sheet.node as Document, "out", "n")
    val handled = DOMResult()
    val sheetHandler = transformers.newTransformerHandler(DOMSource(parse(stylesheet))).apply { setResult(handled) }
    SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader.apply { contentHandler = sheetHandler }
      .parse(InputSource(StringReader(list)))
    check("a stylesheet's handler", handled.node as Document, "out", "n")

    val own = parse("<own>s<end/></own>")
    // A next sibling is refused by Android's DOM, which cannot compare positions; another DOM an app brings can.
    assertThrows(UnsupportedOperationException::class.java) { DOMResult(own.documentElement, own.documentElement.lastChild) }
    transformers.newTransformer().transform(StreamSource(StringReader("<b y='2'>t</b>")), DOMResult(own.documentElement))
    check("an element", own, "b", "y")
    assertEquals("<own>s<end/><b y=\"2\">t</b></own>", write(own))
    val other = DocumentBuilderFactory.newInstance("com.sun.org.apache.xerces.internal.jaxp.DocumentBuilderFactoryImpl", null)
      .newDocumentBuilder().parse(InputSource(StringReader("<own>s<end/></own>")))
    transformers.newTransformer().transform(
      StreamSource(StringReader("<!--c--><b y='2'>t<i/></b>")),
      DOMResult(other.documentElement, other.documentElement.lastChild),
    )
    check("another DOM's element", other, "b", "y")
    assertEquals("<own>s<!--c--><b y=\"2\">t<i/></b><end/></own>", write(other))
    val fragment = own.createDocumentFragment()
    transformers.newTransformer().transform(StreamSource(StringReader("<!--c--><b y='2'/>")), DOMResult(fragment))
    assertEquals(listOf("#comment", "b"), (0 until fragment.childNodes.length).map { fragment.childNodes.item(it).nodeName })
    assertNull(fragment.lastChild.namespaceURI)
  }

  private val stylesheet = """
    <xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
      <xsl:output omit-xml-declaration="yes"/>
      <xsl:template match="/l"><out n="{count(i)}"><xsl:apply-templates select="i"/></out></xsl:template>
      <xsl:template match="i"><v><xsl:value-of select="."/></v></xsl:template>
    </xsl:stylesheet>""".trim()

  @Test
  fun aStylesheetRunsOverADocument() {
    val list = "<l xmlns:p='urn:p' p:q='1'><i>1</i><i a='b'>2</i></l>"
    for (sheet in listOf(DOMSource(parse(stylesheet)), StreamSource(StringReader(stylesheet)))) {
      val out = StringWriter()
      TransformerFactory.newInstance().newTransformer(sheet).transform(DOMSource(parse(list)), StreamResult(out))
      assertEquals("<out n=\"2\"><v>1</v><v>2</v></out>", out.toString())
    }
    val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
    val out = StringWriter()
    TransformerFactory.newInstance().newTransformer(DOMSource(parse(stylesheet)))
      .transform(SAXSource(reader, InputSource(StringReader(list))), StreamResult(out))
    assertEquals("<out n=\"2\"><v>1</v><v>2</v></out>", out.toString())
    // A transformer without a stylesheet asks for the xmlns attributes too, Android's as well as the JDK's, and
    // ExpatReader refuses to parse with both those and namespaces.
    val copied = { InputSource(StringReader("<p:a xmlns:p='urn:p' x='1'>t<!--c--></p:a>")) }
    assertThrows(TransformerException::class.java) { write(SAXSource(reader, copied())) }
    val plain = SAXParserFactory.newInstance().apply { isNamespaceAware = false }.newSAXParser().xmlReader
    assertEquals("<p:a xmlns:p=\"urn:p\" x=\"1\">t<!--c--></p:a>", write(SAXSource(plain, copied())))
  }

  @Test
  fun xpathFindsADocumentsNodes() {
    val document = parse(
      "<shop xmlns:s='urn:s'><item id='1'><name>One</name><s:price>1.5</s:price></item>" +
        "<item id='2'><name>Two<![CDATA[ & more]]></name><s:price>2.5</s:price></item><!--end--><?t d?></shop>",
    )
    val xpath = XPathFactory.newInstance().newXPath()
    xpath.namespaceContext = object : NamespaceContext {
      override fun getNamespaceURI(prefix: String) = if (prefix == "s") "urn:s" else XMLConstants.NULL_NS_URI
      override fun getPrefix(uri: String): String? = null
      override fun getPrefixes(uri: String) = emptyList<String>().iterator()
    }
    val items = xpath.evaluate("/shop/item", document, XPathConstants.NODESET) as NodeList
    assertEquals(2, items.length)
    assertSame(document.getElementsByTagName("item").item(1), items.item(1))
    assertEquals("Two & more", xpath.evaluate("name", items.item(1)))
    assertEquals("2", xpath.evaluate("@id", items.item(1)))
    assertEquals("1", (xpath.evaluate("//name[.='One']/../@id", document, XPathConstants.NODE) as Node).nodeValue)
    assertEquals(4.0, xpath.evaluate("sum(//s:price)", document, XPathConstants.NUMBER) as Double, 0.0)
    assertEquals(true, xpath.evaluate("count(//comment()) = 1 and //processing-instruction('t') = 'd'", document, XPathConstants.BOOLEAN))
    assertEquals("Two & more", xpath.evaluate("string(//item[last()]/name)", document))
    assertEquals("1", xpath.evaluate("preceding-sibling::item/@id", items.item(1)))
    assertEquals("shop", xpath.evaluate("name(ancestor::*[last()])", items.item(0).firstChild.firstChild))
    assertEquals("item", xpath.evaluate("name(..)", (items.item(0) as Element).getAttributeNode("id")))
    assertNull(xpath.evaluate("//none", document, XPathConstants.NODE))
    items.item(0).parentNode.removeChild(items.item(0))
    assertEquals("1", xpath.evaluate("count(//item)", document))
    assertEquals("Two", xpath.compile("//b").evaluate(parse("<a><b>Two</b></a>", namespaces = false)))
    val source = { InputSource(StringReader("<a xmlns='urn:s'><b>1</b></a>")) }
    assertEquals("1", xpath.evaluate("/s:a/s:b", source()))
    assertEquals(1.0, xpath.compile("/s:a/s:b").evaluate(source(), XPathConstants.NUMBER) as Double, 0.0)
    assertThrows(XPathExpressionException::class.java) { xpath.evaluate("/a", InputSource(StringReader("<a>"))) }
    assertThrows(NullPointerException::class.java) { xpath.evaluate("/a", null as InputSource?) }
  }

  @Test
  fun propertiesAreReadAndWritten() {
    val out = ByteArrayOutputStream()
    Properties().apply { setProperty("k", "v <\u00e9>") }.storeToXML(out, "a comment")
    val xml = out.toString("UTF-8")
    assertTrue(xml, xml.contains("<!DOCTYPE properties SYSTEM \"http://java.sun.com/dtd/properties.dtd\">"))
    val read = Properties().apply { loadFromXML(ByteArrayInputStream(xml.toByteArray())) }
    assertEquals(mapOf("k" to "v <\u00e9>"), read.toMap())
  }
}
