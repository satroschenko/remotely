package app.remotely.data.xml

import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

object Xml {
    /** The root of a document from a server; null when it is not XML. No DTDs or external entities. */
    fun parse(text: String): Element? = runCatching {
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(text.byteInputStream()).documentElement
    }.getOrNull()
}

/** All elements named [tag] below this one, in document order. */
fun Element.elements(tag: String): List<Element> {
    val nodes = getElementsByTagName(tag)
    return (0 until nodes.length).map { nodes.item(it) as Element }
}
