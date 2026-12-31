package ufpe

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

internal fun parseXml(xml: ByteArray): Element = DocumentBuilderFactory.newInstance().apply {
    isNamespaceAware = true
    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
}.newDocumentBuilder().apply { setErrorHandler(null) }.parse(ByteArrayInputStream(xml)).documentElement

internal fun Element.children(name: String? = null): List<Element> =
    (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { name == null || it.localName == name }

internal fun Element.descendant(name: String): Element? = getElementsByTagNameNS("*", name).item(0) as? Element
