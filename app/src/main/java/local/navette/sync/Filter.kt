package local.navette.sync

/** Shell-style match of `*` and `?`, like GLib's g_pattern_match_simple. */
fun globMatch(pattern: String, text: String): Boolean {
    var p = 0
    var t = 0
    var star = -1
    var mark = 0
    while (t < text.length) {
        when {
            p < pattern.length && (pattern[p] == '?' || pattern[p] == text[t]) -> { p++; t++ }
            p < pattern.length && pattern[p] == '*' -> { star = p++; mark = t }
            star >= 0 -> { p = star + 1; t = ++mark }
            else -> return false
        }
    }
    while (p < pattern.length && pattern[p] == '*') p++
    return p == pattern.length
}

/**
 * Whether a relative path ('/' separators, folders end with '/') takes part in a pair's sync:
 * hidden parts (unless [hidden]), editor leftovers, Navette's own part files and the [ignore]
 * patterns stay out. The same rules as the desktop app.
 */
fun included(path: String, hidden: Boolean, ignore: List<String>): Boolean {
    if (path.isEmpty()) return false
    val trimmed = path.removeSuffix("/")
    for (part in trimmed.split('/')) {
        if (!hidden && part.startsWith('.')) return false
        if (part.endsWith('~') || part.endsWith(".swp") || part.endsWith(".part") || part == ".goutputstream") return false
        if (part.endsWith(".navette.tmp")) return false
        if (ignore.any { globMatch(it, part) }) return false
    }
    return ignore.none { '/' in it && globMatch(it, trimmed) }
}
