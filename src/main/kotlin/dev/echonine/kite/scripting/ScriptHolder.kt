package dev.echonine.kite.scripting

import dev.echonine.kite.Kite
import java.io.File

data class ScriptHolder(val name: String, val entryPoint: File) {

    companion object {

        const val EXTENSION = ".kite.kts"
        const val FOLDER_ENTRY_POINT = "main.kite.kts"

        // Safety limit for nested folders (and protection against symlink loops).
        private const val MAX_DEPTH = 16

        /**
         * Collects every script inside [scriptsDirectory], including scripts in sub-folders of any depth.
         *
         * The same two rules apply at every level:
         *  - `name.kite.kts` is a standalone script called `name`.
         *  - A folder that contains `main.kite.kts` is a single multi-file script named after the folder.
         *    Its other files are only `@Import`-ed parts, so it is not searched any further.
         *  - Any other folder is just for organizing: it is searched the same way.
         * Folders whose name starts with a dot (e.g. `.git`) are skipped.
         *
         * Script names must be unique. If two scripts share a name, the one closest to the scripts
         * folder (then alphabetically first by path) wins and [onDuplicate] is called with (kept, skipped).
         */
        fun gatherAll(scriptsDirectory: File, onDuplicate: ((ScriptHolder, ScriptHolder) -> Unit)? = null): List<ScriptHolder> {
            val byName = LinkedHashMap<String, ScriptHolder>()
            val visited = HashSet<String>()
            // Breadth-first, so shallower scripts are found (and win on duplicate names) first.
            var level = listOf(scriptsDirectory)
            var depth = 0
            while (level.isNotEmpty() && depth <= MAX_DEPTH) {
                val next = mutableListOf<File>()
                for (dir in level) {
                    if (!visited.add(runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath))) continue
                    val children = dir.listFiles()?.sortedBy { it.name } ?: continue
                    for (child in children) {
                        val holder = when {
                            child.isFile && child.name.endsWith(EXTENSION) ->
                                ScriptHolder(child.name.removeSuffix(EXTENSION), child)
                            child.isDirectory && !child.name.startsWith(".") && File(child, FOLDER_ENTRY_POINT).isFile ->
                                ScriptHolder(child.name, File(child, FOLDER_ENTRY_POINT))
                            child.isDirectory && !child.name.startsWith(".") -> { next += child; null }
                            else -> null
                        } ?: continue
                        val existing = byName[holder.name]
                        if (existing == null) byName[holder.name] = holder
                        else onDuplicate?.invoke(existing, holder)
                    }
                }
                level = next
                depth++
            }
            return byName.values.sortedBy { it.name }
        }

        /**
         * Returns [ScriptHolder] of the script with the specified name (searching sub-folders too), or `null` if it does not exist.
         */
        fun fromName(name: String, scriptsDirectory: File): ScriptHolder? =
            gatherAll(scriptsDirectory).find { it.name == name }

        /**
         * Returns `true` if the specified file is an entry point script, `false` otherwise.
         * (A standalone `.kite.kts` file anywhere under the scripts folder, or the `main.kite.kts` of a script folder.)
         */
        fun isEntryPoint(file: File): Boolean {
            if (!file.name.endsWith(EXTENSION)) return false
            val target = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
            return gatherAll(Kite.Structure.SCRIPTS_DIR).any {
                runCatching { it.entryPoint.canonicalFile }.getOrDefault(it.entryPoint.absoluteFile) == target
            }
        }

    }

}
