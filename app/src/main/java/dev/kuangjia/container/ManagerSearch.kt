package dev.kuangjia.container

/** Per-page display state; filtering never changes the imported inventory or module scope. */
internal class ManagerSearch {
    var expanded = false
    var query = ""
    val term get() = if (expanded) query.trim() else ""

    fun close() { expanded = false; query = "" }

    fun filter(items: List<ManagerItem>, page: ManagerPage): List<ManagerItem> {
        if (page != ManagerPage.APPS && page != ManagerPage.MODULES) return emptyList()
        val keyword = term
        return items.filter { item ->
            (item.record.module != null) == (page == ManagerPage.MODULES) &&
                (keyword.isEmpty() || item.title.contains(keyword, ignoreCase = true) ||
                    item.record.label.contains(keyword, ignoreCase = true) ||
                    item.record.name.contains(keyword, ignoreCase = true))
        }
    }
}
