package io.github.alexeygrigorev.openscan.scan

/**
 * Post-processing enhancement filters (item 6). Stored as stable string ids
 * on pages, documents and settings so persisted values survive renames.
 */
enum class ScanFilter(val id: String, val title: String) {
    DOCUMENT("document", "Document"),
    BLACK_WHITE("bw", "Black & white"),
    GRAYSCALE("gray", "Grayscale"),
    ORIGINAL("original", "Original");

    companion object {
        /** Alexey always picks this: the default everywhere. */
        val DEFAULT = DOCUMENT

        /** Resolves a stored id, falling back to [DEFAULT] for null/unknown. */
        fun fromId(id: String?): ScanFilter = ScanEnhancement.fromId(id).filter

        fun effective(pageFilter: String?, documentFilter: String?, appDefault: String?): ScanFilter =
            ScanEnhancement.effective(pageFilter, documentFilter, appDefault).filter
    }
}

/** A tuned B&W selection fits in the existing stable filter ID column. */
data class ScanEnhancement(val filter: ScanFilter, val intensity: Int = AUTO_INTENSITY) {
    val title get() = filter.title
    val id get() = if (filter == ScanFilter.BLACK_WHITE && intensity != AUTO_INTENSITY) {
        "${filter.id}:$intensity"
    } else {
        filter.id
    }

    companion object {
        const val AUTO_INTENSITY = 50
        private val default = ScanEnhancement(ScanFilter.DEFAULT)

        fun fromId(id: String?): ScanEnhancement = parse(id) ?: default

        fun effective(pageFilter: String?, documentFilter: String?, appDefault: String?): ScanEnhancement =
            parse(pageFilter) ?: parse(documentFilter) ?: fromId(appDefault)

        private fun parse(id: String?): ScanEnhancement? {
            val filter = ScanFilter.entries.firstOrNull { it.id == id }
            if (filter != null) return ScanEnhancement(filter)
            val prefix = "${ScanFilter.BLACK_WHITE.id}:"
            if (id == null || !id.startsWith(prefix)) return null
            val intensity = id.removePrefix(prefix).toIntOrNull()?.takeIf { it in 0..100 } ?: return null
            return ScanEnhancement(ScanFilter.BLACK_WHITE, intensity)
        }
    }
}
