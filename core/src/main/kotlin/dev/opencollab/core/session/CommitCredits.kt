package dev.opencollab.core.session

/** A guest credited in a commit: a `Co-authored-by` trailer with the email they chose to give. */
data class CoAuthor(val name: String, val email: String) {
    val trailer: String get() = "$TRAILER: ${name.replace(Regex("[<>\\r\\n]"), "").trim()} <$email>"

    companion object {
        const val TRAILER = "Co-authored-by"
        const val MAX_EMAIL = 254
        private val EMAIL = Regex("""[^\s<>@,;"]+@[^\s<>@,;"]+\.[^\s<>@,;"]+""")

        fun isValidEmail(email: String): Boolean = email.length <= MAX_EMAIL && EMAIL.matches(email)
    }
}

/**
 * Who edited which shared file since it was last committed, for `Co-authored-by` trailers. Only
 * guests who gave an email are recorded. Paths are relative to the shared project folder. It is
 * kept by the host's IDE, so it outlives the session: the host may commit after the guests left.
 * Thread-safe.
 */
class CommitCredits(private val maxPaths: Int = 10_000) {
    /** Oldest first; each path's authors in the order they first edited it. */
    private val byPath = LinkedHashMap<String, LinkedHashSet<CoAuthor>>()

    @Synchronized
    fun record(path: String, author: CoAuthor) {
        // Dedupe by email: a guest who renamed themselves is still one person.
        val authors = byPath.getOrPut(path) { LinkedHashSet() }
        authors.removeIf { it.email.equals(author.email, ignoreCase = true) }
        authors += author
        while (byPath.size > maxPaths) byPath.remove(byPath.keys.first())
    }

    /** [from] was renamed or moved to [to]: whoever edited it keeps the credit under the new name. */
    @Synchronized
    fun renamed(from: String, to: String) {
        val prefix = "$from/"
        for (path in byPath.keys.filter { it == from || it.startsWith(prefix) }) {
            val authors = byPath.remove(path) ?: continue
            val target = to + path.removePrefix(from)
            authors.forEach { record(target, it) }
        }
    }

    /** The people who edited any of [paths], each once, in the order they first appear. */
    @Synchronized
    fun forPaths(paths: Collection<String>): List<CoAuthor> = distinct(paths.flatMap { byPath[it].orEmpty() })

    /** Everyone who edited a file that has not been committed since. */
    @Synchronized
    fun all(): List<CoAuthor> = distinct(byPath.values.flatten())

    /** [paths] were committed: only later edits are credited in the next commit. */
    @Synchronized
    fun committed(paths: Collection<String>) {
        paths.forEach { byPath.remove(it) }
    }

    @Synchronized
    fun clear() = byPath.clear()

    /** Each email once, where it first appears, with the latest name it was recorded under. */
    private fun distinct(authors: List<CoAuthor>): List<CoAuthor> {
        val byEmail = LinkedHashMap<String, CoAuthor>()
        authors.forEach { byEmail[it.email.lowercase()] = it }
        return byEmail.values.toList()
    }

    companion object {
        private val TRAILER_LINE = Regex("""^[A-Za-z][A-Za-z0-9-]*: .+""")

        /**
         * [message] with a trailer for each of [authors] it does not credit yet (matched by email).
         * Trailers go in the message's last paragraph when it already is one, else in a new one.
         */
        fun withTrailers(message: String, authors: List<CoAuthor>): String {
            val credited = Regex("""^${CoAuthor.TRAILER}:.*<([^>]+)>\s*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
                .findAll(message).map { it.groupValues[1].lowercase() }.toSet()
            val missing = authors.filter { it.email.lowercase() !in credited }
            if (missing.isEmpty()) return message
            val body = message.trimEnd()
            val lines = missing.joinToString("\n") { it.trailer }
            if (body.isEmpty()) return lines
            // A first line like "fix: typo" looks like a trailer, so a message without a body only
            // counts as trailers when they are all co-authors.
            val trailerBlock = if (body.contains("\n\n")) {
                body.substringAfterLast("\n\n").lines().all { TRAILER_LINE.matches(it) }
            } else {
                body.lines().all { it.startsWith("${CoAuthor.TRAILER}:", ignoreCase = true) }
            }
            return body + (if (trailerBlock) "\n" else "\n\n") + lines
        }

        /** [message] without the exact trailers of [authors] (those [withTrailers] added), and the blank lines they leave. */
        fun withoutTrailers(message: String, authors: List<CoAuthor>): String {
            if (authors.isEmpty()) return message
            val trailers = authors.map { it.trailer }.toSet()
            val kept = message.lines().filter { it.trimEnd() !in trailers }
            return if (kept.size == message.lines().size) message else kept.joinToString("\n").trimEnd()
        }
    }
}
