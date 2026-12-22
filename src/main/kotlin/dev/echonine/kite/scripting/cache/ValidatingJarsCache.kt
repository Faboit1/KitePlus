package dev.echonine.kite.scripting.cache

import dev.echonine.kite.Kite
import java.io.File
import java.util.zip.ZipFile
import kotlin.script.experimental.api.CompiledScript
import kotlin.script.experimental.api.ScriptCompilationConfiguration
import kotlin.script.experimental.host.SourceCode
import kotlin.script.experimental.jvm.CompiledJvmScriptsCache
import kotlin.script.experimental.jvmhost.CompiledScriptJarsCache

/**
 * [CompiledScriptJarsCache] which falls back to compiling when a cached jar is unusable.
 *
 * A jar cut short (e.g. the server died while writing it) is otherwise "loaded" without its classes,
 * or throws on every attempt, and the script stays offline until someone deletes the file.
 */
class ValidatingJarsCache(
    private val fileFor: (SourceCode, ScriptCompilationConfiguration) -> File
) : CompiledJvmScriptsCache {

    override fun get(script: SourceCode, scriptCompilationConfiguration: ScriptCompilationConfiguration): CompiledScript? {
        val file = fileFor(script, scriptCompilationConfiguration)
        if (!file.exists()) return null
        return try {
            // Fails if the file is not a complete zip: its index is written last.
            ZipFile(file).close()
            CompiledScriptJarsCache { _, _ -> file }.get(script, scriptCompilationConfiguration)
        } catch (e: Exception) {
            Kite.INSTANCE?.logger?.warning("Cached script ${file.name} is damaged (${e.message}), compiling again.")
            file.delete()
            null
        }
    }

    override fun store(compiledScript: CompiledScript, script: SourceCode, scriptCompilationConfiguration: ScriptCompilationConfiguration) {
        val file = fileFor(script, scriptCompilationConfiguration)
        try {
            CompiledScriptJarsCache { _, _ -> file }.store(compiledScript, script, scriptCompilationConfiguration)
        } catch (e: Exception) {
            // The script itself compiled fine; only the next start is slower.
            Kite.INSTANCE?.logger?.warning("Could not cache compiled script ${file.name}: ${e.message}")
            file.delete()
        }
    }

}
