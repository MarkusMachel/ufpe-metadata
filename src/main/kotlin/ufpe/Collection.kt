package ufpe

/** What a collector reports at the end. [unknown] counts elements that have no place in the field list. */
class CollectionResult(val articles: Int, val failures: Int, val unknown: Map<String, Int>)

/** A list that did not arrive whole, so nothing can be concluded from what is missing in it. */
class ListIncomplete(message: String) : Exception(message)
